# Glean 拾零

拾零（Glean）是一个面对 18—28 岁的在校大学生和初入职场者，从日常生活事务所蕴含的信息碎片中“拾起”零碎事务、并自动组织成可执行安排的 AI 日程助手。它以聊天、通知、截图、语音等日常信息为输入，在用户授权的前提下识别其中的待办事项，抽取时间、地点、对象与期限，结合用户的空闲时段和地理关系生成可调整的安排，并在合适的时间与地点给出提醒。

## 目录结构

| 目录 | 说明 |
| --- | --- |
| `docs/` | 需求说明书、概要设计、接口设计，以及跨端枚举契约 `docs/contract/enums.json` |
| `infra/` | 本地开发依赖编排：PostgreSQL 16 + Redis 7（MinIO 可选） |
| `server/` | Spring Boot 后端：账号授权、采集接入、任务中心、排程、提醒、视图投影（端口 8080） |
| `web/` | Vue 3 前端：登录、采集台、收件箱、日程、任务详情、授权与设备（端口 5173） |
| `external/` | 独立推理服务：RapidOCR 图片识别 + SenseVoice 语音转写（端口 8001） |

## 功能模块

| 模块 | 已实现 | 尚未实现 |
| --- | --- | --- |
| `account` | 短信登录、JWT 刷新、L0–L3 授权、设备心跳、审计 | — |
| `ingest` | 文本/通知/截图/语音接入、QQ 与微信回调、5 分钟指纹去重、规则初筛、加密附件 | 跨来源语义合并（#40） |
| `task` | 规则抽取（类型/标题/时间/地点）、置信度三档分流、编辑确认完成取消撤销、修订历史、CSV 导出、增量同步 | 真实大模型抽取（#35，当前为桩） |
| `plan` | 贪心排程、改期与版本留痕、.ics 导出 | CP-SAT 求解与超时降级（#42/#43） |
| `remind` | 触发器注册与到点投递、免打扰/频次/去重抑制、ack/snooze、断线补发 | — |
| `view` | 收件箱与日历投影、客户端配置 | — |

## 快速开始

```bash
# 1. 中间件（PostgreSQL / Redis）
docker compose -f infra/docker-compose.yml up -d

# 1b. 数据库角色需要 CREATEDB（compose 的 POSTGRES_USER 默认是超级用户，已满足）
#     测试会自己建一次性库 glean_task_test_<随机>，退出时删除

# 2. 后端（8080，Windows 用 .\mvnw.cmd）
cd server && ./mvnw spring-boot:run

# 3. AI 识别服务首次初始化（之后后端启动时会自动拉起 8001）
cd external
python -m venv .venv
source .venv/bin/activate        # Windows: .venv\Scripts\activate
pip install -r requirements.txt
python download_models.py
# 可选：手动启动（后端默认会自动启动）
# uvicorn app:app --host 0.0.0.0 --port 8001

# 4. 前端（5173，/api 代理到 8080）
cd web && pnpm install && pnpm dev
```

浏览器打开 `http://127.0.0.1:5173`，开发环境手机号 `13800000000`、验证码 `123456`。

## 测试

```powershell
cd server
.\mvnw.cmd test                    # 全量（约 230 例）；需要 Postgres + glean_task_test
.\mvnw.cmd -Dtest=RulePrefilterTest test
```

测试分两种 profile：带 `@ActiveProfiles("test")` 的每个 JVM 拿一个一次性库 `glean_task_test_<随机>`
（Redis db 15，退出即删）；其余用默认 profile 直连开发库 `glean`。细节与已知坑见 `AGENTS.md` 的「Testing quirks」。
