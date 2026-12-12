# AGENTS.md

Glean（拾零）is a Chinese AI scheduling assistant built as a modular monolith. Seven modules live in `server/` (`common`, `account`, `ingest`, `task`, `plan`, `remind`, `view`); the pipeline runs 采集 → 抽取 → 排程 → 提醒 → 视图投影 end to end. What is still **not** implemented: CP-SAT (`GREEDY` only) and three-way semantic dedupe. LLM extraction is implemented (`OpenAiCompatibleExtractionGateway`) but **off by default** (`glean.task.extract.enabled=false`); with the switch off, extraction stays rule-only.

## Repo map

- `server/` — Spring Boot 4.2 / Java 17 REST API on `8080`; packages under `com.soothingtech.glean.{common,account,ingest,task,plan,remind,view}`. Per-module layering is `api` / `app` / `domain` / `facade` / `event`; cross-module calls go through `facade` only (enforced by `server/src/test/java/com/soothingtech/glean/arch/ArchitectureTest.java`).
- `web/` — Vue 3 + TypeScript + Element Plus + Pinia. Vite dev server on `5173`, proxies `/api` to `8080`. Pages: 登录 / 采集台 / 收件箱 / 日程 / 任务详情 / 授权 / 设备.
- `external/` — standalone FastAPI OCR/ASR service on `8001` (Python 3.10–3.12). Not part of Maven or pnpm builds. With `glean.external.auto-start=true` (default in `application.yml`) the backend launches it from `.venv` on startup and stops it on shutdown; tests skip this. First-time venv/model setup is still manual (`external/README.md`).
- `infra/docker-compose.yml` — PostgreSQL 16 (`5432`) + Redis 7 (`6379`). MinIO is optional and behind the `storage` profile.
- `docs/` — design docs and `docs/contract/enums.json` (enum contract source).
- `skills/` — vendored Matt Pocock engineering skills (MIT, snapshot of `mattpocock/skills`). Install notes in `skills/README.md`; not part of Maven, pnpm or any build.
- There is no CI, lint, formatter, or frontend test setup. Do not go looking for them.

## 模块与端点速查

| 模块 | 职责 | 主要端点（`/api/v1`） |
| --- | --- | --- |
| `account` | 账号、JWT、授权级别、设备心跳、审计 | `/auth/*`、`/consent`、`/devices`、`/audit` |
| `ingest` | 采集接入、去重、初筛、OCR/ASR 代理、附件 | `/ingest/{manual,notification,bot/qq,bot/wechat,sources,fragments,attachments,stats,retries}` |
| `task` | 任务域、抽取、置信度分流、写路径、修订历史、导出、增量同步 | `/tasks`、`/tasks/{id}/…`、`/tasks/batch`、`/tasks.csv`、`/sync/changes` |
| `plan` | 排程（GREEDY）、改期与版本留痕、.ics 导出 | `/plans`、`/plans/replan`、`/plans/{id}/move`、`/plans.ics` |
| `remind` | 触发注册、抑制、投递、ack/snooze、断线补发 | `/reminders`、`/reminders/pending`、`/reminders/{id}/{ack,snooze}` |
| `view` | 只读投影（收件箱/日历）与客户端配置 | `/views/inbox`、`/views/calendar`、`/views/client` |

迁移为 `V1`–`V11`（account → ingest → task → poi → plan → reminder → ingest_source_state_split）。跨模块只允许走 `facade` 包。

## Commands (PowerShell, run in the stated directory)

```powershell
# from repo root
docker compose -f infra/docker-compose.yml up -d

# backend
cd server
.\mvnw.cmd spring-boot:run
.\mvnw.cmd test                                # 230 cases; needs Postgres (test DBs are created per JVM)
.\mvnw.cmd -Dtest=RulePrefilterTest test       # one class; add #methodName for one method
# pin a specific database instead of the disposable one:
#   -Dglean.test.datasource.url=jdbc:postgresql://127.0.0.1:5432/glean_task_test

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

- No H2 and no Testcontainers. Tests use the real Postgres/Redis from `infra/docker-compose.yml` and run Flyway; start Docker first or context loading fails.
- All `@SpringBootTest` classes must use `@ActiveProfiles("test")` (`#85`). They get a **disposable database per JVM**: `TestDataSourceConfig` creates `glean_task_test_<random>` on first use and drops it on exit (`#74`); an explicit `-Dglean.test.datasource.url` or `GLEAN_TEST_DB_URL` still wins, and `GLEAN_TEST_DB_NAME` / `GLEAN_TEST_DB_DROP_ON_EXIT` tune the rest. Those tests use Redis db 15. Creating the database needs the `glean` role to have **CREATEDB** — the compose `POSTGRES_USER` is a superuser, a plain role on a native cluster is not. When adding a `@SpringBootTest`, include `@ActiveProfiles("test")` (copy the annotation block from `TaskSkeletonIntegrationTest`).
- `IngestOcrIntegrationTest` also calls the real `external` service at `http://127.0.0.1:8001` and skips itself via `Assumptions` when the port is closed. Pure unit tests (`RulePrefilterTest`, `TextNormalizerTest`, `TimeExpressionParserTest` without context, `TaskStatusTest`, `ArchitectureTest`) need no infrastructure.
- Integration tests are not isolated or rolled back; existing tests namespace data with random phone numbers. Do not assume a clean database.

## 本地测试与迁移（2026-12 更新）

下面几条都是实测踩出来的，能省下新人半天：

- **一次跑全量现在是稳的**：`cd server && .\mvnw.cmd clean test`（约 2–3 分钟，230 例）。
  曾经大面积 `Failed to load ApplicationContext` 的根因是 PostgreSQL `53300 too many clients`
  （`@SpringBootTest` 上下文各自带连接池），已通过 `spring.test.context.cache.maxSize=4` +
  测试期 Hikari 连接数收紧修掉（#75）。
- **所有 `@SpringBootTest` 都必须挂 `@ActiveProfiles("test")`**（#85）：它们会拿到一次性库，
  不再读写开发库 `glean`。新增集成测试时不要漏这行。
- **配置改动必须跑一次解析/启动校验**：`application.yml` 曾因合并时 `task:` 少两个空格而整份
  无法解析，应用起不来、151 个测试 error（#84）。仓库没有 CI，这类错误只能靠本地冒烟拦住。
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
- Ingest is synchronous: consent check → adapter check → normalize → dedupe → rule prefilter → `message_fragment` + outbox. Task creation happens **asynchronously** on the other side of the outbox: `MessageIngestedConsumer` reads `glean:events:message_ingested` and calls `TaskSkeletonService`, which runs rule extraction (`RuleExtractor` + `TimeExpressionParser` + `PlaceAligner`) and lands a `task` row. LLM extraction is off by default (`glean.task.extract.enabled=false`); when enabled it calls an OpenAI-compatible endpoint through `OpenAiCompatibleExtractionGateway`, merges rule-first, and falls back to rules on any failure. Provider config is `GLEAN_LLM_BASE_URL` / `GLEAN_LLM_API_KEY` / `GLEAN_LLM_MODEL`; the prompt lives in `server/src/main/resources/prompts/extract/v1-system.txt`. When the user's LLM is active, rule-prefilter misses are still enqueued (`LlmAvailability` from common); `TaskSkeletonService` skips them if the model is off or produces nothing, so chat messages do not become placeholder tasks.
- 大模型管理在「权限控制 → 大模型管理」：`GET/PUT/DELETE /api/v1/llm/config` 与 `POST /api/v1/llm/test`。配置按用户隔离，写到本机 `server/data/llm/<userId>.json`，API Key 用同目录 `.secret.key` 做 AES-GCM 加密，**不进数据库、不进日志、接口只回掩码**；本机配置优先于 `GLEAN_LLM_*` 环境变量，删除后自动回退。页面保存后无需重启。
- 用户信息库在「权限控制 → 用户信息库」：`GET/PUT/DELETE /api/v1/profile`，按用户写到本机 `server/data/profile/<userId>.json`；只有大模型生效时才允许 `enabled=true`（`UserProfileService` 校验）。抽取时 `OpenAiCompatibleExtractionGateway` 会把已启用的条目作为补全参考，系统提示词要求“不确定就留 null、不得把信息库当原文证据、补全字段置信度 ≤ 0.6”；审计只记条数与开关，不记内容。
- 采集页「AI 处理」按钮调用 `POST /api/v1/ai/preview`（task 模块）：同步跑规则 + 大模型并返回预览，**不落库**；同时把结果写入 Redis `glean:ai:preview:<userId>:<previewId>`（30 分钟）。用户确认后「提交采集」带上 `aiPreviewId`，`TaskSkeletonService` 优先复用该结果，**不再二次调用模型**；token 过期或 Redis 不可用时才回退到重新抽取。
- Consumer idempotency has two layers: a Redis key per `eventId` plus the `uq_task_fragment` unique index. Failed records stay in the PENDING list and are re-claimed via XCLAIM; after `glean.task.max-delivery-attempts` they move to `glean:events:message_ingested:dead`. The consumer itself can be disabled with `glean.task.consumer-enabled` (tests do this).
- Scheduling (`plan`) is a **greedy** solver today, not CP-SAT: `PlanService` writes `solver=GREEDY`. Rescheduling inserts a new row and back-fills `superseded_by` on the old one; `GET /api/v1/plans` returns only the current version.
- Reminders (`remind`) are Redis-ZSET delayed triggers with suppression: quiet hours, per-task-per-day cap and a dedupe window live under `glean.remind.suppress.*`; suppressed deliveries are still persisted with `result=SUPPRESSED`.
- Views (`view`) are read-only projections over `TaskQueryFacade` + `MessageQueryFacade` — they must not touch repositories directly (`ArchitectureTest` enforces this).
- Uploaded attachments are AES-GCM encrypted under `server/data/attachments` (gitignored) when run from `server/`.
- QQ 官方机器人有两条接法：采集页 `POST /api/v1/ingest/qq-official/login` 保存 AppID/AppSecret（`qq_official_binding`，AppSecret AES-GCM 密文）并直连平台 Gateway；或由桥接进程转发到 `/api/v1/ingest/bot/qq-official`（受 `qq-official.enabled` 控制）。页面登录优先成为事件归属用户，进程重启自动恢复。

## Frontend gotchas

- All HTTP goes through `src/api/http.ts`: it injects the Bearer token, unwraps `{code,data}`, refreshes on 401, and maps error codes. Add API calls there/through it rather than using raw `axios`.
- The frontend calls relative `/api/v1/...`; let the Vite proxy handle the backend origin in development.
- Routes: `/ingest` (default), `/inbox`, `/calendar`, `/tasks/:id`, `/consent`, `/devices`. `/audit` redirects to `/ingest`, although older docs still describe an audit page.
- View pages live in `web/src/views/*.vue` and call through `src/api/{views,tasks,plans,reminders}.ts`; those modules already wrap `http.ts`, so don't call axios directly from a page.

## Reference

- Login for local development: phone `13800000000`, code `123456` (`glean.auth.dev-fixed-code`); Postgres uses database `glean`, user `glean`, password `glean_dev_pwd`.
- `server/http/auth.http` and `server/http/ingest.http` contain ready-to-send IDEA HTTP requests. The task/plan/remind/view endpoints (**not** covered by those files yet) are documented in `docs/5.7.3接口设计.md`.
- Enum source of truth: `docs/contract/enums.json` — currently `SourceType`, `ConsentLevel`, `TaskType`, `TaskStatus`, `TimePrecision`, `TaskRevisionAction`, `PlanSolver`, `ReminderState`, `ReminderChannel`, `ReminderResult`. Adding an enum means updating that file first, then the Java enum (code/db/label), then `web/src/api/http.ts` if it surfaces an error code.
- Interface contract: `docs/5.7.3接口设计.md` (endpoints, DTOs, evidence shape); module design: `docs/概要设计-初稿.md`; domain: `GLOSSARY.md` + `docs/adr/`. Where docs conflict with code or `pom.xml`, trust the code.

## Agent skills

### Issue tracker

Issues live in the team repo's GitHub Issues (`SoothingTech/Glean`), via the `gh` CLI. See `docs/agents/issue-tracker.md`.

### Triage labels

Five canonical triage roles, each label string equal to its role name. See `docs/agents/triage-labels.md`.

### Domain docs

Single-context: `GLOSSARY.md` at the repo root plus `docs/adr/`. See `docs/agents/domain.md`.