# 0008 提醒投递：先轮询，后推送通道

- 状态：已采纳（轮询）；推送通道待建
- 日期：2026-12

## 背景

提醒到点由服务端 `pollDue` 处理：把 ARMED 改成 SENT 并记录 result。
但**客户端怎么知道**有提醒了？当前没有任何推送通道：

- `ReminderFired` 事件已经就位（消息里有 channel/result），但还没有消费者把消息送到浏览器；
- 前端只能靠用户手动刷新或重新进页面。

## 决定

1. 日程页**每 30s 轮询** `GET /reminders/pending`，并在页面重新可见时立刻刷新一次；
   30s 足够覆盖"到点后看到提醒"的体验，代价是每人每 30s 一次小请求。
2. **不引入半成品的 WS/SSE**：EventSource 不能带 `Authorization` 头，
   若把 token 放 URL，需要额外的安全权衡（日志、代理、Referer）；
   而连接管理、断线重连、跨实例广播（2 实例部署）都需要一起解决，做一半会比轮询更差。
3. 事件已经存在，**推送通道接入时不需要改提醒主流程**：新消费者订阅
   `glean:events:reminder_fired`，把消息转成 SSE/WS 帧即可。

## 影响

- 用户不再需要手动刷新才能看到刚触发的提醒；
- 有最多 30s 的可见延迟，文档与 PR 里都如实标注，不声称"实时"；
- 轮询失败静默（不影响日程主视图），空列表不显示操作按钮。

## 备选方案

| 方案 | 为什么暂不选 |
| --- | --- |
| WebSocket | 需要连接管理 + 心跳 + 鉴权（token 走 query 或子协议） + 跨实例广播；单机先做会留下多实例 bug |
| SSE | 比 WS 简单，但 EventSource 同样不能带 header，且 2 实例部署需要 Redis pub/sub 桥接 |
| 长轮询 | 服务端要维护挂起请求与超时，复杂度接近 SSE，收益却不如直接做 SSE |
| 什么都不做 | 提醒只能靠用户刷新，等于功能没完成 |

## 迁移路径（未来）

1. 后端加 `ReminderStreamService`（userId → emitters）+ `ReminderFiredConsumer` 订阅事件；
2. 安全层允许该路径从 query 取 token（与现有 `/ws/` 一致）；
3. 前端把 30s 轮询换成 EventSource，保留"可见性恢复时拉一次 pending"作为兜底补发。
