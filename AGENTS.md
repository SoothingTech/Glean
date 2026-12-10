# AGENTS.md

Glean（拾零）is a Chinese AI scheduling assistant built as a modular monolith. Only **account/auth** and **ingest (collection)** are implemented in `server/`; the task, plan, remind, and view modules exist only in `docs/`, not in code.

## Repo map

- `server/` — Spring Boot 4.2 / Java 17 REST API on `8080`; packages under `com.soothingtech.glean.{common,account,ingest}`.
- `web/` — Vue 3 + TypeScript + Element Plus + Pinia. Vite dev server on `5173`, proxies `/api` to `8080`.
- `external/` — standalone FastAPI OCR/ASR service on `8001` (Python 3.10–3.12). Not part of Maven or pnpm builds. With `glean.external.auto-start=true` (default in `application.yml`) the backend launches it from `.venv` on startup and stops it on shutdown; tests skip this. First-time venv/model setup is still manual (`external/README.md`).
- `infra/docker-compose.yml` — PostgreSQL 16 (`5432`) + Redis 7 (`6379`). MinIO is optional and behind the `storage` profile.
- `docs/` — design docs and `docs/contract/enums.json` (enum contract source).
- `skills/` — vendored Matt Pocock engineering skills (MIT, snapshot of `mattpocock/skills`). Install notes in `skills/README.md`; not part of Maven, pnpm or any build.
- There is no CI, lint, formatter, or frontend test setup. Do not go looking for them.

## Commands (PowerShell, run in the stated directory)

```powershell
# from repo root
docker compose -f infra/docker-compose.yml up -d

# backend
cd server
.\mvnw.cmd spring-boot:run
.\mvnw.cmd test                                # also runs *IntegrationTest classes
.\mvnw.cmd -Dtest=RulePrefilterTest test       # one class; add #methodName for one method

# frontend
cd web
pnpm install
pnpm dev
pnpm build                                     # `vite build` only — does not typecheck
```

`pnpm build` will not catch TypeScript errors (no `vue-tsc`/`tsc` step).

External service is only needed for OCR/ASR work:

```powershell
cd external
python -m venv .venv
.\.venv\Scripts\Activate.ps1
pip install -r requirements.txt
python download_models.py
uvicorn app:app --host 0.0.0.0 --port 8001
```

## Testing quirks

- No H2 or Testcontainers. Tests use the real Postgres/Redis from `infra/docker-compose.yml` and run Flyway. Start Docker first or context loading fails.
- Tests with `@ActiveProfiles("test")` get a disposable database per JVM: `TestDataSourceConfig` creates `glean_task_test_<random>` on first use and drops it on exit (`#74`). Override with `GLEAN_TEST_DB_NAME`, `GLEAN_TEST_DB_DROP_ON_EXIT`, or `GLEAN_TEST_DB_URL`.
- All `@SpringBootTest` classes must use `@ActiveProfiles("test")`; they then get the disposable database above. Add the annotation to any new integration test. Pure unit tests need no infrastructure.
- `IngestOcrIntegrationTest` also calls the real `external` service at `http://127.0.0.1:8001`; it fails when that service is down. Pure unit tests (`RulePrefilterTest`, `TextNormalizerTest`, `ChatScreenshotParserTest`, `ExternalClientTest`) need no infrastructure.
- Integration tests are not isolated or rolled back; existing tests namespace data with random phone numbers.

## 本地测试与迁移（2026-12 更新）

以下几条都是实测踩出来的，能省下新人半天：

- **一次跑全量现在是稳的**：`cd server && .\mvnw.cmd clean test`（约 2–3 分钟，230 条）。
  曾经大面积 `Failed to load ApplicationContext` 的根因是 PostgreSQL `53300 too many clients`——
  每个 `@SpringBootTest` 上下文自带连接池，缓存上下文叠加打满 `max_connections`。
  已通过 `spring.test.context.cache.maxSize=4` + 测试期 Hikari 连接数收紧修掉（#75）。
- **所有 `@SpringBootTest` 都必须挂 `@ActiveProfiles("test")`**（#85）：它们会拿到一次性库，
  不再读写开发库 `glean`。新增集成测试时不要漏这行。
- **后台事件消费者在测试里默认关闭**（`glean.task.consumer-enabled=false`）。
  需要消费链路的用例（`TaskSkeleton*`、`DuplicateTaskConcurrency`、`ConsumerRetryTest`）用
  `@TestPropertySource` 显式打开；否则同一 JVM 内多个上下文会互相抢 Redis stream 里的消息（#77）。
- **迁移号是全队共用序列，只增不改**：合并前先 `ls server/src/main/resources/db/migration` 看当前最大号。
  撞号时只改文件名（SQL 内容不动）。2026-12 已发生三次顺延（V6→V9、V7/V8→V9/V10、V9→V11）。

另外两条操作纪律：

- 测试库：test profile 每次 JVM 自动创建 `glean_task_test_<随机>`，退出时自动删除（`#74`）。
  需要保留现场排查时设 `GLEAN_TEST_DB_DROP_ON_EXIT=false`。
  开发库若遇到 `Migration checksum mismatch for version 6`（V6 曾在 rebase 中改写），用 `scripts/reset-dev-db.ps1` 重建；
  重跑前也可执行 `docker exec glean-redis redis-cli -n 15 FLUSHDB`，减少偶发失败。
- **不要用「只在未合入分支上存在」的锚点做字符串替换**：本仓库已两次出现替换静默失效
  （路由挂载、Controller 端点各一次）。替换后必须校验锚点存在，并用构建产物/接口实调验证。

## Backend gotchas

- This is **Spring Boot 4.2**, not 3.x (docs still say 3.2). Use Boot 4 starter names such as `spring-boot-starter-webmvc`. Jackson is Jackson 3: import `tools.jackson.databind.*`, not `com.fasterxml.jackson.*`.
- Persistence is JPA/Hibernate, not MyBatis (docs are stale). Schema is owned by Flyway in `server/src/main/resources/db/migration/V*.sql`; Hibernate is `ddl-auto: validate`. Add a new migration instead of editing an applied one or changing DDL behavior.
- Success responses are `{"code":"0","data":...}` (`ApiResponse`); errors are `{"code":"Exxxx","message":...}`. Keep `common/ErrorCodes` in sync with `web/src/api/http.ts` (`CODE_MESSAGES`) and docs 5.8.1.
- Security is stateless JWT. Only `/api/v1/auth/{sms-code,login,refresh}` and actuator health are public; everything else needs a Bearer token.
- Consent levels are cumulative `L0`–`L3`; compare only via `ConsentLevel.covers()`, never ad-hoc ordinal checks. New users default to `L1`.
- Device presence is heartbeat-based: `AppShell.vue` posts `/api/v1/devices/heartbeat` every 60 s and `DeviceService.ONLINE_WINDOW` is 3 minutes. Do not treat `revokedAt == null` alone as online.
- Media limits differ: images are 10 MB (`glean.ingest.max-attachment-mb`) and audio is 20 MB (`glean.ingest.max-audio-mb`). They are enforced in `IngestView.vue`, `AttachmentService`, Spring multipart config, and `external/app.py`; update all layers together.
- External OCR/ASR health is exposed at `GET /api/v1/ingest/external/status`; the ingest UI shows a retryable warning and `E1005` when it is unreachable.
- Enum contract: API/events use `code`, DB stores `db` (e.g. `TaskType` is Chinese), UI uses `label`; source is `docs/contract/enums.json`.
- Ingest is synchronous: consent check → adapter check → normalize → dedupe → rule prefilter → `message_fragment` + outbox. There is no LLM extraction or task creation yet.
- Uploaded attachments are AES-GCM encrypted under `server/data/attachments` (gitignored) when run from `server/`.

## Frontend gotchas

- All HTTP goes through `src/api/http.ts`: it injects the Bearer token, unwraps `{code,data}`, refreshes on 401, and maps error codes. Add API calls there/through it rather than using raw `axios`.
- The frontend calls relative `/api/v1/...`; let the Vite proxy handle the backend origin in development.
- Routes are `/ingest`, `/consent`, `/devices`. `/audit` redirects to `/ingest`, although older docs still describe an audit page.

## Reference

- Login for local development: phone `13800000000`, code `123456` (`glean.auth.dev-fixed-code`); Postgres uses database `glean`, user `glean`, password `glean_dev_pwd`.
- `server/http/auth.http` and `server/http/ingest.http` contain ready-to-send IDEA HTTP requests for the implemented APIs.
- Interface contract: `docs/5.7.3接口设计.md`; module design: `docs/概要设计-初稿.md`. Where docs conflict with code or `pom.xml`, trust the code.

## Agent skills

### Issue tracker

Issues live in the team repo's GitHub Issues (`SoothingTech/Glean`), via the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Five canonical triage roles, each label string equal to its role name. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `GLOSSARY.md` at the repo root plus `docs/adr/`. See `docs/agents/domain.md`.