-- V14: 多渠道重复消息挂载表（P6）
-- 同一事件的新消息直接挂载到已有主任务下，不再新建重复任务；
-- message_id 唯一索引同时作为异步消费的幂等兜底。

CREATE TABLE IF NOT EXISTS task_merged_source (
    id         UUID PRIMARY KEY,
    task_id    UUID NOT NULL REFERENCES task(id) ON DELETE CASCADE,
    message_id UUID NOT NULL,
    merged_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX IF NOT EXISTS uq_task_merged_source_message
    ON task_merged_source(message_id);

CREATE INDEX IF NOT EXISTS idx_task_merged_source_task
    ON task_merged_source(task_id, merged_at ASC);
