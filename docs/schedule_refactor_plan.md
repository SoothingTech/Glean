# 拾零 Glean — 日程（Schedule）模块交互与界面重构方案

> 文档状态：待评审确认（确认后按 P1 → P4 分阶段实施，本文档编写阶段未改动任何业务代码）  
> 调研范围：前端 `web/src/views/CalendarView.vue`、`web/src/api/{plans,reminders,views,tasks}.ts`、`web/src/styles/app.css`、`web/src/layouts/AppShell.vue`、`web/src/components/inbox/*`；后端 `plan`、`remind`、`view`、`task` 模块控制器、服务、DTO、仓储与集成测试。

---

## 一、现状调研与前后端接口盘点

### 1.1 现有前端实现痛点梳理

当前日程页 [CalendarView.vue](../web/src/views/CalendarView.vue) 为早期单日骨架，存在以下核心体验与工程问题：

1. **单日视角与空间浪费**：仅支持按天查询（`[anchor, anchor + 1d)`）和固定的 `09:00–21:00` 12 行表格；缺少周/月全局视野，且卡片被塞进整小时行内无法按真实时长渲染。
2. **顶栏与卡片信息过载**：
   - 卡片正上方存在突兀的文字「刷新」按钮；右上角直接裸露技术化按钮「导出 .ics」。
   - 日程卡片同时平铺时间、标题与整段 `plan.reason`（「因为截止时间是…所以安排在…」），缺少分类色彩辨识与点击详情入口。
3. **拖拽体验粗糙**：使用 HTML5 原生 Drag & Drop，只能按整小时（60 分钟）落点，无法跨天、无 15 分钟刻度吸附、无预览框/冲突预警、无撤销，且点击与拖拽无位移防抖。
4. **提醒模块草稿感强**：堆在页面最底部，直接暴露后端内部通道枚举 `POLL`（`item.channel === 'WS' ? '应用内提醒' : item.channel`），且**不展示关联日程标题**，用户根本不知道提醒对应哪件事；操作按钮样式松散，无法与日历联动定位。
5. **容器宽度偏窄**：`AppShell.vue` 中 `.shell__content` 全局限制 `max-width: 1080px`，用于 7 列周视图 + 右侧可折叠提醒面板时偏局促，需为日程路由增加宽幅适配。

---

### 1.2 前后端接口能力盘点矩阵

| 需求域 | 现有接口与代码位置 | 当前能力评估 | 发现的缺口 / 隐蔽问题 | 最小化后端扩展方案（0 DDL 迁移） |
| --- | --- | --- | --- | --- |
| **周/月区间查询** | `GET /api/v1/plans?from=&to=`<br>（`PlanController` → `PlanService.range`） | **已支持任意 ISO-8601 区间**，返回当前版本（`superseded_by IS NULL`）且与 `[from, to)` 相交的方案，按 `startAt` 升序。 | 1. `PlanView` 仅含 `id/taskId/title/start/end/reason/solver/version`，**缺少任务分类（`taskType`/`taskTypeLabel`）、`deadline`、地点摘要及任务状态/版本**，无法直接渲染卡片左侧分类色条与 DDL 关联。<br>2. `PlanService.range` 逐条调用 `taskQueryFacade.byId()`，周/月视图存在 **1+N 查询**。<br>3. **幽灵日程隐患**：任务执行 `done`/`cancel`/`reopen` 后通过 Redis Stream 异步删方案（`TaskClosedConsumer` 5 秒轮询），若前端操作后立即刷新 `/plans`，5 秒内会读到残留旧方案。 | 1. 在 `TaskQueryFacade` 增加批量只读方法 `byIds(userId, taskIds)`（提供 `default` 实现防破坏外部调用），消除 1+N。<br>2. `PlanView` 末尾**追加可选字段**：`taskType`、`taskTypeLabel`、`deadline`、`place`、`taskStatus`、`taskVersion`（纯增量，向后兼容既有测试）。<br>3. `PlanService.range()` 过滤掉关联任务已非活跃态（非 `CONFIRMED`/`SCHEDULED`）的方案，彻底消除 5 秒异步残留。 |
| **全天 / DDL 横条** | `GET /api/v1/views/calendar?from=&to=`<br>（`ViewController` → `CalendarProjector`） | **已存在**：按左闭右开区间返回含 `windowStart..windowEnd` 或纯 `deadline` 点事件的活跃任务。 | 返回结果包含 `CANDIDATE`/`PENDING_CONFIRM` 未确认事项，且 `CalendarProjector` 单状态上限 100 条。 | **无需新增后端接口**。前端并发拉取 `/plans` 与 `/views/calendar`，仅提取 `CONFIRMED`/`SCHEDULED` 且为纯截止型（无排程时段或 DDL 日期独立于排程日）或跨天的条目渲染在顶部「全天 / 截止」横条中。 |
| **拖拽跨天改期 & 时长拉伸** | `POST /api/v1/plans/{id}/move`<br>Query: `start`, `end`<br>Header: `If-Match: <version>` | **已支持跨天改期与时长拉伸**（`start`/`end` 均为完整 ISO-8601），自带版本乐观锁（`E5003`）与时间重叠拦截（`E3003`）；成功后返回新版 `PlanView`（新 `id` + `version + 1`）。 | 1. **作息窗硬限制**：`PlanService.move()` 当前硬编码 `DAY_START=09:00`、`DAY_END=21:00`（第 216–220 行），若前端时间轴滚动到 `08:00` 或用户手动拖到 `08:30`/`21:30` 会被后端 400 拒绝。<br>2. **固定限制**：单次时长 ≤ 4 小时；禁止改到过去（`< now - 1min`）。<br>3. **拖拽后撤销**：可复用 `move` 反向移回原时段，无需新接口（若原时间已落入过去则降级提示）。 | 保持 AI 自动排程 `replan` 作息窗 `09:00–21:00` 不变；将**手动 `move`** 允许时段放宽为可配置范围（建议默认 `06:00–23:30`，经 `glean.plan.manual-start`/`manual-end` 配置，默认仍满足当日不跨零点且不破坏任何已有测试）。 |
| **详情浮层原文与字段** | `GET /api/v1/tasks/{taskId}`<br>（`TaskController.detail`） | 已返回 `source`（`text`/`capturedAt`/`conversationId`/`sourceType`）、`evidence` 码位区间、`placeName`、`deadline`、`version`。 | `TaskDetailView` 尚未透出 V13 收件箱重构新增的 `placeText`、`senderLabel`、`note`；`TaskSourceView` 缺少 `channelLabel`、`conversationName`、`appName`、`sender`。 | 在 `TaskDetailView` 与 `TaskSourceView` 末尾追加上述可选字段（向后兼容）。取件码、链接、会议号等关键字段由前端正则提取工具从原文 + 地点中实时高亮并提供一键复制。 |
| **浮层快捷操作栏** | - 完成：`POST /api/v1/tasks/{id}/done`<br>- 退回收件箱：`POST /api/v1/tasks/{id}/reopen`<br>- 取消：`POST /api/v1/tasks/{id}/cancel`<br>- 撤销：`POST /api/v1/tasks/{id}/undo`<br>- 重排：`POST /api/v1/plans/replan` | `done`、`reopen`、`cancel`、`undo` 均**已完备**，且 `done`/`cancel`/`reopen` 均自动发布 `TaskClosed` 释放时段与提醒。 | 1. **缺少单条任务重排接口**：现有 `/plans/replan` 为全局重排，在单个日程浮层点「重新排程」若触发全局重排，会误打乱用户其他已手动摆放的日程。<br>2. **无物理删除接口**：系统按审计设计采用软终态 `CANCELLED`（7 天内可在收件箱历史恢复）。 | 1. 新增 **`POST /api/v1/plans/{id}/replan`**：仅针对单条方案调用现有贪心 `place()` 在其余方案占用的忙时之外重找空闲时段（保留版本链与提醒重登记，不扰动其他日程）。<br>2. 「删除」按钮映射为 `POST /api/v1/tasks/{id}/cancel`（提供二次确认或 5 秒撤销条，文案清晰标注「删除日程 / 移出待办」），不新增硬删除接口。 |
| **提醒查询与交互闭环** | - 待确认：`GET /api/v1/reminders/pending`<br>- 列表：`GET /api/v1/reminders`<br>- 确认：`POST /api/v1/reminders/{id}/ack`<br>- 稍后：`POST /api/v1/reminders/{id}/snooze` | 已具备 30s 轮询补发、绝对时间 `snooze`（支持任意 `+10分`/`+30分`）、单条 `ack`。 | 1. **`ReminderView` 缺少关联日程上下文**：当前仅返回 `id/planId/taskId/triggerAt/channel/state/result`，**完全没有 `taskTitle`、`taskType`、`planStart/planEnd`、`place` 与原文摘要**！<br>2. **缺少「全部已读」批量确认接口**。<br>3. 点击「已完成」时 `cancelForTask` 只取消 `ARMED` 提醒、不自动关闭已 `SENT` 的提醒，前端需串联 `doneTask` + `ackReminder`。 | 1. **架构合规扩展 `ReminderView`**（见下方 1.3 节防循环依赖说明）：批量补充 `taskTitle`、`taskType`、`taskTypeLabel`、`planStart`、`planEnd`、`place`、`sourceSnippet`（截断 120 字用于提炼关键信息徽章）。<br>2. 新增 **`POST /api/v1/reminders/ack-all`**：将当前用户所有已送达待确认提醒（同 `pending` 7 天窗口口径）原子标为 `ACKED`，过 `ConsentLevel.L1` 门禁，返回 `{ ackedCount }`。<br>3. 临近提示条（30 分钟内即将开始）：前端复用 `GET /api/v1/plans?from=<now>&to=<now+2h>` 随 30s 轮询独立拉取，**无需新接口**。 |
| **多格式导出** | `GET /api/v1/export/plans.ics?from=&to=`<br>（`PlanExportController`） | **已支持**按区间生成标准 RFC 5545 `.ics`，`UID=plan.id` 幂等不重复。 | 前端原固定写死导出 `[anchor, anchor + 30d)`；无 PNG / PDF 导出。 | **无需后端改动**。PNG 与 PDF 在前端客户端生成；`.ics` 改为按当前视图区间（或扩展至未来 30 天）直接复用 `exportPlansIcs`。 |

### 1.3 后端模块依赖与架构门禁核查

依据 `AGENTS.md` 与 [ArchitectureTest.java](../server/src/test/java/com/soothingtech/glean/arch/ArchitectureTest.java) 的硬约束（跨模块只允许经 `facade` 包调用，且不得引入 Spring Bean 循环依赖）：

- **已有依赖方向**：`PlanService` → `ReminderService`、`TaskQueryFacade`、`TaskStatusFacade`；`PlanQueryFacadeImpl` → `PlanRepository`、`TaskQueryFacade`（**不依赖** `ReminderService`）。
- **新增依赖方向（无环、全走 `facade`）**：
  - `ReminderService` 注入 `TaskQueryFacade`（`task.facade`）、`MessageQueryFacade`（`ingest.facade`）、`PlanQueryFacade`（`plan.facade`）。
  - 在 `PlanQueryFacade` 新增只读方法 `Map<UUID, PlanTimeView> byIds(UUID userId, Collection<UUID> planIds)`；在 `TaskQueryFacade` 新增只读方法 `Map<UUID, TaskView> byIds(UUID userId, Collection<UUID> taskIds)`。
- **数据库迁移**：上述所有后端扩展均**零 DDL 改动**，不需要新增 `V15__*.sql`。

---

## 二、前端依赖评估与多格式导出选型

当前 [web/package.json](../web/package.json) 依赖非常轻量，仅包含 `vue`、`vue-router`、`pinia`、`element-plus`、`axios`（无图标库、无导出库）。需注意项目 `pnpm build` 仅运行 `vite build` 而不做 TypeScript 类型检查，因此改造过程中每个阶段均需手动运行 `npx tsc --noEmit` + `pnpm build` 双校验。

### 2.1 导出方案对比（PNG + A4 PDF）

> **核心风险提示**：中文字体是前端生成 PDF 的最大陷阱。`jspdf` 内置字体仅支持 Latin-1，直接用 `doc.text("日程")` 写入中文会**全部乱码**；若内嵌中文字体包（如思源黑体 TTF），打包体积会暴涨 **5–15 MB**，严重破坏现有轻量构建。因此必须借助浏览器的系统中文渲染能力（Canvas 2D 或打印排版）。

| 对比维度 | 方案 A（推荐）：原生 Canvas 2D（PNG） + 懒加载 `jspdf`（A4 PDF） | 方案 B：`html-to-image`（PNG） + 懒加载 `jspdf`（A4 PDF） | 方案 C（零依赖备选）：原生 Canvas 2D（PNG） + 专用 A4 打印页 `window.print()` |
| --- | --- | --- | --- |
| **新增依赖与首屏增量** | 仅 `jspdf`（约 95 KB gzip）；通过 `await import('jspdf')` 按需加载，**首屏体积增量 0 KB** | `html-to-image` (~15 KB) + `jspdf` (~95 KB)，均按需加载 | **0 新增依赖** |
| **中文渲染与清晰度** | 2x–3x Retina Canvas 直接调用系统字体（`PingFang SC` / `Microsoft YaHei`），**中文 100% 锐利无乱码** | 依赖 SVG `<foreignObject>` 序列化 DOM，中文可用但需处理 `skipFonts` | PNG 为 2x Canvas；PDF 由浏览器原生排版输出，**矢量文字可复制** |
| **视觉与稳定性** | 专绘浅色卡片（标题区 + 日/周/月版式 + 分类色条 + 拾零柔和页脚），**< 50ms 完成**，彻底规避 Element Plus 全局 CSS 序列化、滚动裁切与 Safari/Firefox `foreignObject` 兼容隐患 | 可用 Vue 模板写导出 DOM，但 Element Plus 庞大 CSS 样式表与 CSS 变量在跨浏览器 `foreignObject` 导出中易出现耗时抖动、阴影/圆角失真 | PNG 稳定高效；PDF 依赖用户浏览器打印对话框，部分用户不熟悉「目标打印机 → 另存为 PDF」且需注意开启背景图形 |
| **用户体验** | PNG / PDF / .ics **全部支持一键静默下载**，文件名自动带日期区间（如 `拾零日程-2026年12月第2周.pdf`）；周/月自动横向 A4、日视图纵向 A4 | 一键下载，但复杂视图下偶发白图或排版微偏 | PNG/.ics 一键下载；PDF 会弹出系统打印预览弹窗 |
| **维护成本** | 独立封装在 `utils/scheduleExport.ts`（约 300 行纯 TS），逻辑清晰可单测 | 需额外维护一套离屏导出 Vue 组件并处理样式隔离 | 中等，需额外维护打印 iframe HTML 模板 |

**推荐结论**：优先选用 **方案 A（原生 Canvas 2D 渲染 + 按需动态导入 `jspdf`）**。
- 仅引入一个主流成熟包 `jspdf`，并通过动态 `import('jspdf')` 拆入独立懒加载 chunk，**不增加首屏包体积、不破坏现有 Vite 构建**。
- PNG 与 PDF 共享同一套高质量 Canvas 2D 浅色卡片渲染器（带日期范围标题、时间轴/月历排版、低饱和分类色条、空态提示与「拾零 Glean · 让碎片各归其位」柔和页脚），确保视觉高度一致、中文零乱码、100% 一键直接下载。
- （若您更倾向**完全零新增 npm 依赖**，我们可无缝切换至方案 C。）

### 2.2 其他交互能力依赖评估（均 0 新增依赖）

- **拖拽改期与时长拉伸**：不使用第三方日历大库（如 FullCalendar 体积重且与「拾零」极简设计语言割裂），也不沿用 HTML5 Drag & Drop API，而是基于浏览器原生 **Pointer Events（`pointerdown` / `pointermove` / `pointerup`）** 编写轻量拖拽引擎：
  - 天然支持 **5px 移动阈值**，彻底消除「点击看详情」与「拖动改期」冲突；
  - 实时计算列索引与 15 分钟吸附刻度，支持周视图丝滑跨天拖动与底边拉伸调整结束时间；
  - 完全可控的视觉反馈（原位虚线框、半透明目标预览框、跟随光标/预览框的实时时间标签、重叠冲突红框预警）。
- **图标体系**：延续 `AppShell.vue` 现有约定，全部使用轻量内联 SVG，不引入 `@element-plus/icons-vue`。
- **详情浮层定位**：通过 `Teleport to="body"` + 视口边界碰撞计算（优先卡片右侧，空间不足自动翻转至左侧/上下并做纵向贴边夹紧），配合点击外部与 `Esc` 关闭，避免卡片位于网格边缘或小屏时被裁切溢出。

---

## 三、界面与交互架构设计

### 3.1 视觉系统延续与莫兰迪分类色板

延续 [app.css](../web/src/styles/app.css) 的「晨曦亮色」设计令牌（画布 `#f4f6f8`、纯白卡片 `#ffffff`、主墨绿 `--pine: #1b6b5a`、柔和浅绿 `--pine-soft: #edf6f3`、细线 `--line: #e6ecea`），为 5 类任务定义低饱和莫兰迪色板（卡片本体采用**左侧 3px 实色条 + 极浅透气底色 + 深灰标题**，高密度周视图下依然清爽不花哨）：

| 任务分类 (`TaskType`) | 左侧色条 | 卡片底色 | 边框 / 悬停边框 | 分类文字色 |
| --- | --- | --- | --- | --- |
| `PICKUP` 取件 | `#1b6b5a`（主墨绿） | `#f2f9f7` | `#d5eae3` / `#9ccbc0` | `#145346` |
| `PAYMENT` 缴费 | `#c27803`（暖琥珀） | `#fefaf2` | `#f5e2ba` / `#e5be73` | `#92400e` |
| `BOOKING` 预约 | `#3b6ea5`（雾霾蓝） | `#f3f7fc` | `#d3e2f4` / `#99bce2` | `#244c77` |
| `RETURN` 归还 | `#7c639c`（浅芋紫） | `#f8f5fc` | `#e2d9ef` / `#bfa9dc` | `#564172` |
| `APPOINTMENT` 约定 | `#2e7d6b`（青灰松） | `#f4f8f7` | `#d6e6e2` / `#9cc5bc` | `#1f594c` |

### 3.2 页面布局与信息层级

```text
+--------------------------------------------------------------------------------------+
| [日程]                                                                               |
|  [<] [今天] [>]  2026年12月 · 第2周   [ 日 | 周 | 月 ]   [↻] [🔔 2] [导出 ▾] [重新排程] |
+--------------------------------------------------------------------------------------+
| ⚡ 临近提醒条（Next Up，仅30分钟内有即将开始日程时显示，可关闭）                           |
|    「12 分钟后开始 · 14:30–15:00 去菜鸟驿站取快递」        [定位到日程]  [×]            |
+------------------------------------------------------------------+-------------------+
|  [全天 / 截止]  周一       周二        周三 (今天)   ...   周日   | 提醒面板（可折叠） |
|                 —     [截止:交报告]      —                —      | 无待确认默认收起   |
+------------------------------------------------------------------+                   |
| 08:00 |         |          |  ======当前时间线======  |           | [全部已读]   [×]  |
| 09:00 | [▌取件 ] |          |  [▌预约体检      ]     |           |                   |
|       |         |          |  [ 09:30–10:30   ]     |           | ● 即将开始 · 5分后 |
| 10:00 |         | [▌交水费] |                        |           |   去菜鸟驿站取快递 |
|  ...  |         |          |  (点击卡片 → 弹出浮层)  |           |   [取件码 4-2-108] |
| 22:00 |         |          |                        |           |   [稍后▾][完成][知道了] |
+------------------------------------------------------------------+-------------------+
                                 [ 底部居中 5 秒撤销条：已调整至 周六 14:15–14:45  撤销 × ]
```

- **宽幅布局适配**：在 `AppShell.vue` 中仅对 `route.name === 'calendar'` 追加 `.shell__content--wide`（`max-width: 1380px`，`padding: 20px 28px 32px`），其他页面保持 `1080px` 不变。
- **时间轴范围与默认滚动**：周/日视图渲染 `00:00–24:00` 完整时间轴（`08:00–22:00` 为纯白主活跃区，其余深夜时段使用极淡灰底区分），进入页面或切换「今天」时自动平滑滚动到 `max(07:30, 当前小时 - 1)`（非今天则滚动到 `08:00` 或当日首个日程前 30 分钟），保证首屏即见活跃时段、无大片空白。
- **提醒面板自适应**：
  - 待确认提醒为 0 时默认收起，100% 宽度留给周视图。
  - 宽屏（`≥ 1280px`）展开为右侧内联 320px 卡片面板；窄屏（`< 1280px`）自动以 `el-drawer` 抽屉浮层展开，绝不挤压 7 列周视图。
  - 顶栏右上角铃铛图标常驻，有未读待确认提醒时展示醒目角标数字。

### 3.3 前端组件与模块拆分规划

对标 `web/src/components/inbox/` 的清晰分层，新增 `web/src/components/schedule/` 与配套工具模块：

- `web/src/views/CalendarView.vue`：页面编排与数据/轮询状态中心（视图模式、锚点日期、方案/DDL/详情缓存/提醒加载、30s 轮询与页面可见性启停）。
- `web/src/components/schedule/ScheduleToolbar.vue`：紧凑顶栏（日期导航 `< 今天 >`、区间标题、`日 | 周 | 月` 分段切换、刷新图标按钮、提醒铃铛角标按钮、导出下拉菜单、「重新排程」主按钮）。
- `web/src/components/schedule/NextUpBanner.vue`：30 分钟内即将开始的日程临近提示条（倒计时刷新、点击定位高亮、会话级关闭）。
- `web/src/components/schedule/ScheduleAllDayStrip.vue`：周/日视图顶部简洁的全天/DDL 横条（展示截止型事项与跨天事项，支持点击打开详情）。
- `web/src/components/schedule/ScheduleTimeGrid.vue`：周视图（7 列）与日视图（1 列）共用的连续时间轴网格、当前时间指示线、并排重叠布局、Pointer 拖拽改期与底边时长拉伸引擎。
- `web/src/components/schedule/ScheduleEventCard.vue`：瘦身后的日程卡片（左侧分类色条 + 精炼标题 + 时间段；最小可读高度 `28px` 防 5–10 分钟任务过扁；定位高亮脉冲动画）。
- `web/src/components/schedule/ScheduleMonthGrid.vue`：7 列标准月历网格（周一至周日起始，每格最多展示 3 条紧凑胶囊色块，超出折叠为 `+N 项` 弹层/展开，点击日期头切至该日日视图）。
- `web/src/components/schedule/ScheduleEventPopover.vue`：点击卡片弹出的轻量详情浮层（四大分区：标题/时间微调/DDL、AI 排程说明、可折叠原始采集信息与关键字段高亮一键复制、快捷操作栏）。
- `web/src/components/schedule/ScheduleReminderPanel.vue`：重构后的提醒面板/抽屉（语义清洗、倒计时/超时文案、关键信息徽章、点击定位高亮、次级操作按钮组、`全部已读`）。
- `web/src/components/schedule/ScheduleUndoToast.vue`：复用 `UndoToast.vue` 视觉风格的撤销条（支持拖拽改期撤销与任务变更撤销）。
- `web/src/utils/scheduleDates.ts`：周一基准周区间、月历网格生成、标题格式化（如 `2026年12月 · 第2周`）、15 分钟吸附、ISO 偏移时间格式化、倒计时/超时相对文案。
- `web/src/utils/scheduleMeta.ts`：5 类莫兰迪配色映射、提醒状态/语义清洗（严禁暴露 `POLL`/`WS`/`DELIVERED`/`GREEDY`）、关键字段提取（取件码/核销码、URL 链接、会议号、地点）。
- `web/src/utils/scheduleExport.ts`：Canvas 2D 日/周/月浅色卡片图渲染（PNG） + 动态导入 `jspdf` 生成 A4 PDF + 复用 `.ics` 导出。

---

## 四、分阶段实施计划与验收点

为控制单次变更风险并确保每步可独立验证，整体重构拆分为 **4 个阶段（P1–P4）**。每阶段完成后均执行 `npx tsc --noEmit`、`pnpm build` 与后端 `.\mvnw.cmd test` 验证。

### P1：多视图切换、顶栏精简、卡片瘦身与详情弹窗

**后端最小化变更**
1. `TaskQueryFacade` / `TaskQueryService`：新增 `byIds(UUID userId, Collection<UUID> taskIds)` 批量查询；扩展 `TaskDetailView` 追加 `placeText`、`senderLabel`、`note`，扩展 `TaskSourceView` 追加 `channelLabel`、`conversationName`、`appName`、`sender`。
2. `PlanView` / `PlanService`：
   - `PlanView` 末尾追加 `taskType`、`taskTypeLabel`、`deadline`、`place`、`taskStatus`、`taskVersion`；
   - `PlanService.range()` 改为批量查任务并过滤掉非 `CONFIRMED`/`SCHEDULED` 的残留方案；
   - 新增单条任务重排接口 `POST /api/v1/plans/{id}/replan`（仅重排该任务，复用 `place()`，不干扰其他已有方案）。
3. 补全 `PlanIntegrationTest` 中对新增字段、非活跃任务过滤及单条重排的断言。

**前端实现**
1. 适配 `web/src/types/api.ts`、`web/src/api/plans.ts`（新增 `replanSingle`）、`web/src/api/views.ts`（新增 `fetchCalendar`）。
2. `AppShell.vue` + `app.css` 增加 `calendar` 路由宽幅容器支持。
3. 实现 `ScheduleToolbar`、`ScheduleAllDayStrip`、`ScheduleTimeGrid`（渲染骨架、自动滚动至 08:00/当前时间线、当前时间线、卡片真实时长比例定位）、`ScheduleEventCard`（仅展示色条 + 精炼标题 + 时间段）、`ScheduleMonthGrid`（每格最多 3 条胶囊 + `+N 项`，点击日期进日视图）。
4. 实现 `ScheduleEventPopover`（点击卡片附近防溢出弹出、点击外部/`Esc` 关闭、快捷时间微调、DDL 展示、AI 排程说明、可折叠原文+证据高亮+取件码/地点/链接一键复制、快捷操作栏：`标记已完成` / `重新排程` / `退回收件箱` / `删除`）。
5. 暂保留精简入口衔接既有提醒逻辑，留待 P3 彻底重构。

**P1 验收点**
- [ ] 进入 `/calendar` 默认展示**本周（周一至周日）周视图**，自动滚动至活跃时段，首屏无大片空白。
- [ ] 顶栏分段切换 `日 | 周 | 月` 与 `<` / `今天` / `>` 流畅工作，标题清晰（如 `2026年12月 · 第2周`）；刷新已改为图标按钮。
- [ ] 存在纯截止型或跨天事项时，周/日视图顶部展示简洁「全天 / 截止」横条；月视图每格 ≤ 3 条胶囊，超出折叠 `+N 项`，点击某天快速切至该日日视图。
- [ ] 卡片本体仅含左侧分类色条 + 标题 + 时间段；点击弹出详情浮层，边缘卡片不溢出视口，点击空白或 `Esc` 关闭。
- [ ] 浮层内可快捷微调时间、展开查看原文与来源、高亮并一键复制取件码/地点/链接；执行「标记已完成」「单条重新排程」「退回收件箱」「删除」后日历**立即**更新，刷新页面无幽灵残留。
- [ ] `npx tsc --noEmit`、`pnpm build` 零报错；后端 `PlanIntegrationTest` 与全量 `.\mvnw.cmd test` 通过。

---

### P2：丝滑拖拽改期、跨天移动与时长拉伸

**后端最小化变更**
1. `PlanService.move()`：将手动改期作息窗抽为可配置项 `glean.plan.manual-start`（默认 `06:00`）与 `glean.plan.manual-end`（默认 `23:30`），保留自动 `replan` 仍为 `09:00–21:00`；补充边界单测。

**前端实现**
1. 在 `ScheduleTimeGrid` 接入基于 Pointer Events 的拖拽与拉伸引擎：
   - **点击防误触**：按下后移动距离超过 `5px` 才进入拖拽态，否则正常触发点击弹出详情浮层。
   - **真实时长与吸附**：按真实时长比例渲染（最小可读高度 `28px`），拖动时按 **15 分钟刻度吸附**。
   - **跨天拖拽**：周视图支持任意跨列跨天拖动。
   - **视觉反馈**：拖动时原位置保留虚线占位；目标位置展示半透明预览框并实时浮动目标时间标签（如 `周六 14:15–14:45`）；若目标时段与已有日程重叠或落入过去时间，预览框呈现醒目红色预警边框及冲突提示（如 `与「预约体检」冲突`）。
   - **时长拉伸**：卡片底部边缘热区（6px）支持拖拽拉伸结束时间（15 分钟步进，受 15 分钟–4 小时与冲突检测约束）。
2. 实现 `ScheduleUndoToast`：松手落库成功后弹出轻量提示条（`已调整至 周六 14:15–14:45` + `撤销` 按钮），5 秒内点击可一键恢复原时段；后端返回 `E3003`/`E5003` 时平滑回弹并给出清晰提示。

**P2 验收点**
- [ ] 点击日程卡片直接弹出浮层，轻抖鼠标（< 5px）不误触发拖拽。
- [ ] 周视图可平滑跨列跨天拖动，15 分钟刻度精准吸附，原位虚线占位、目标半透明预览框与实时时间胶囊同步跟随无闪烁。
- [ ] 拖至冲突时段或过去时段时给出明确红色预警边框，冲突提交被拦截或报错回弹不留脏状态。
- [ ] 拖动卡片底边可流畅调整结束时间（15 分钟步进，≤ 4 小时）。
- [ ] 松手后弹出 `已调整至 …` + `撤销` 提示条，点击撤销可准确还原到原时段并刷新版本。
- [ ] `npx tsc --noEmit`、`pnpm build` 及后端测试全绿。

---

### P3：提醒模块彻底重构与日历联动

**后端最小化变更**
1. `PlanQueryFacade` / `PlanQueryFacadeImpl`：新增只读 `PlanTimeView(id, taskId, start, end)` 与 `byIds(userId, planIds)`。
2. `ReminderView` / `ReminderService`：
   - 注入 `TaskQueryFacade`、`PlanQueryFacade`、`MessageQueryFacade`（全走 `facade`，无循环依赖）；
   - `ReminderView` 末尾追加 `taskTitle`、`taskType`、`taskTypeLabel`、`planStart`、`planEnd`、`place`、`sourceSnippet`；
   - `list()` 与 `pending()` 统一批量装配，避免 1+N；
   - 新增 `POST /api/v1/reminders/ack-all`（L1 门禁，批量确认当前用户待确认提醒）。
3. 补全 `ReminderIntegrationTest`（校验返回关联任务标题/时间、批量已读、L0 拒绝与跨用户隔离）并运行 `ArchitectureTest`。

**前端实现**
1. 移除页面底部的旧提醒卡片；顶栏增加带未读角标的提醒切换按钮。
2. 实现 `ScheduleReminderPanel`（宽屏右侧可折叠面板 / 窄屏抽屉；无待确认提醒时默认收起，有未读角标提示）：
   - **语义清洗**：彻底隐藏 `POLL`/`WS`/`DELIVERED` 等后端枚举，依据 `planStart` 与当前时间映射友好中文状态标签与图标（`即将开始`、`待确认`、`已超时`）以及相对倒计时/超时文案（如 `8 分钟后开始`、`已超时 15 分钟`）。
   - **关键信息展示**：每条提醒显示关联日程标题 + 分类色点 + 关键信息徽章（取件码/地点等，支持点击复制）+ 触发/开始时间。
   - **交互闭环**：
     - 点击某条提醒，日历自动切换至对应日期/视图，平滑滚动至该卡片位置并触发 2.5 秒脉冲高亮；
     - 清晰次级操作按钮组：`稍后提醒`（下拉或双按钮 `+10分` / `+30分`）、`已完成`（联动 `doneTask` + `ackReminder` 并刷新日历）、`知道了`（`ackReminder`）；
     - 面板顶部提供「全部已读」按钮。
3. 实现 `NextUpBanner`：独立轻量拉取未来 30 分钟内即将开始的日程，在日历上方展示单行可关闭临近提示条，点击可直接定位卡片。

**P3 验收点**
- [ ] 页面底部不再有旧提醒列表；无待确认提醒时提醒面板收起，周视图占满完整主区域宽度。
- [ ] 界面任何位置**绝不出现** `POLL`、`WS`、`DELIVERED`、`GREEDY` 等后端内部枚举字符串。
- [ ] 每条提醒清晰展示日程标题、状态标签、相对倒计时/超时说明及关键信息徽章（如有）。
- [ ] 点击任意提醒，日历自动定位至对应日期与时段并短暂高亮目标卡片（跨周亦可正确跳转）。
- [ ] `稍后提醒（+10分 / +30分）`、`已完成`、`知道了`、「全部已读」全部闭环生效；30 分钟内即将开始的日程展示可关闭的 Next Up 提示条。
- [ ] `npx tsc --noEmit`、`pnpm build`、`ArchitectureTest` 及后端全量测试通过。

---

### P4：多格式去技术化导出与全量回归验收

**前端实现**
1. 在 `web/` 安装轻量依赖 `jspdf`（采用动态 `import('jspdf')` 按需加载，不影响首屏加载）。
2. 将顶栏原「导出 .ics」替换为 **「导出」下拉菜单**（面向普通用户文案）：
   - **导出为图片（PNG）**：通过 `utils/scheduleExport.ts` 的 Canvas 2D 渲染器生成 2x 高清浅色卡片图（适配当前 `日 / 周 / 月` 视图，顶部展示日期范围标题与视图名称，主体保留低饱和莫兰迪分类色块与清晰排布，底部带「拾零 Glean」柔和页脚与导出日期）并触发下载。
   - **导出为 PDF**：按需加载 `jspdf`，将高清晰度渲染图排版至标准 A4 纸张（周/月视图自动横向 A4，日视图纵向 A4，保留优雅页边距与页眉/页脚），一键下载 `.pdf` 存档/打印。
   - **同步到系统日历（.ics）**：置于菜单末位，附带副文案「导入 Apple / 手机系统日历」，按当前视图时间区间（周/月取当前展示区间，日视图取当日或当月可选范围，默认当前视图覆盖区间并至少覆盖 7 天）复用现有 `exportPlansIcs` 接口。
3. 全量视觉走查、空态/密集重叠态/长标题截断/小屏响应式微调与端到端回归测试。

**P4 验收点**
- [ ] 顶栏仅见「导出」下拉菜单，三项文案清晰友好、层级符合预期；菜单触发导出时有 loading 态与成功提示。
- [ ] 分别在日视图、周视图、月视图导出 PNG，图片中文字体清晰无乱码、无截断/滚动条伪影，含日期标题与「拾零 Glean」柔和页脚。
- [ ] 分别导出 PDF，可一键下载并在系统 PDF 阅读器正常打开，A4 排版端正适合打印。
- [ ] 「同步到系统日历（.ics）」正常下载有效 `.ics` 文件，现有后端导出契约零破坏。
- [ ] `npx tsc --noEmit`、`pnpm build`（确认 `jspdf` 独立拆包不膨胀主 chunk）、后端 `.\mvnw.cmd test`（全量用例）全部通过。

---

## 五、已确认的关键决策项与补充细化

> 以下决策已由用户评审确认，将作为 P1–P4 实施基线：

1. **PDF 导出技术选型**：采纳 **方案 A（原生 Canvas 2D 渲染 PNG + 按需懒加载 `jspdf` 一键下载 A4 PDF，首屏 0 体积增量）**。
2. **手动改期时段边界**：自动排程 `replan` 保持 `09:00–21:00`，手动改期 `move` 放宽为可配置的 **`06:00–23:30`**（`glean.plan.manual-start` / `glean.plan.manual-end`）。
3. **详情浮层「删除」按钮语义**：映射为 `POST /api/v1/tasks/{id}/cancel`（移出日程 + 5 秒撤销条 + 7 天内可在收件箱历史恢复），界面文案面向普通用户，不暴露技术术语。
4. **提醒面板展开策略**：**默认收起**，顶栏铃铛展示未读角标，点击后再展开（宽屏 ≥1280px 右侧内联面板 / 窄屏抽屉），避免挤压 7 列周视图；30 分钟内即将开始的日程由顶部 `Next Up` 提示条兜底。

**确认补充细化（纳入对应阶段验收）**：
- **短日程卡片排版（P1/P2）**：高度较矮（`< 44px`，如 10–30 分钟日程）切换为单行紧凑展示并溢出省略，悬停展示完整标题与时间，防止文字溢出卡片边界。
- **周视图区间标题（P1）**：在「某年某月 · 第N周」旁补充具体起止日期（如 `12/07 – 12/13`），消除跨月周歧义。
- **P4 导出视野裁切**：导出日/周视图 PNG 与 PDF 时，默认裁切聚焦在 `08:00–22:00`，若当期存在更早或更晚的日程再动态扩展，避免大片深夜空白。
