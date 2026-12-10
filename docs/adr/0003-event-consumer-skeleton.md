# 0003 事件消费者的统一骨架

- 状态：已采纳（MessageIngested / TaskClosed）
- 日期：2026-12

## 背景

Redis Stream 是"至少一次"语义：不 ack 会留在 PEL，进程重启会重投。
如果每个消费者各写一套，很容易漏掉去重、死信、回收这些必要环节。

## 决定

消费者统一遵循以下骨架：

1. **消费组**：`XGROUP CREATE key 0-0` 起；日志落在 `0-0` 意味着历史事件会被 `>` 依次投递
   （注意：`XREADGROUP` 传**显式 ID** 读到的只是本消费者 PEL，**不是**历史——踩过）。
2. **每轮先确保组存在**：流存在但组缺失（首次启动、组被删、Redis 重建）时就地建组；
   不用字符串匹配 `NOGROUP`（Spring 会包成 `Error in execution`，匹配很脆）。
3. **eventId 去重**：`SETNX` + TTL；Redis 异常时按"首次处理"继续（宁可重复，不可漏处理）。
4. **超时 pending 回收**：只对空闲超过阈值的记录发 XCLAIM；
   投递次数超上限写死信流并 ack。
5. **处理成功才 ack**；失败留着下一轮重试。

## 影响

- 两个消费者行为一致，排查时有共同心智模型。
- 测试可注入独立流 key / 组后缀，避免同一 JVM 内多个上下文互相抢消息。

## 备选方案

- RabbitMQ / Kafka：运维成本比当前单体阶段需要的高。
- Spring 的 `@StreamListener`/容器：本项目用 `StringRedisTemplate` 手写，便于控制
  PEL 与死信细节。
