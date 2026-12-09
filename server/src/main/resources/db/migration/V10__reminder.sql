-- V8 提醒服务骨架（glean-remind）：触发器与投递结果
-- 依据 docs/概要设计-初稿.md 5.3.5 与 docs/5.7.3接口设计.md 5.7.3.6

CREATE TABLE reminder (
    id         uuid PRIMARY KEY,
    user_id    uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    plan_id    uuid        REFERENCES plan (id) ON DELETE CASCADE,
    task_id    uuid        NOT NULL REFERENCES task (id) ON DELETE CASCADE,
    trigger_at timestamptz NOT NULL,
    channel    varchar(16) NOT NULL,
    state      varchar(16) NOT NULL,
    result     varchar(32),
    created_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_reminder_state CHECK (state IN ('ARMED', 'SENT', 'CANCELLED')),
    CONSTRAINT ck_reminder_channel CHECK (channel IN ('WS', 'POLL', 'LOCAL')),
    CONSTRAINT ck_reminder_result CHECK (result IS NULL OR result IN ('DELIVERED', 'ACKED', 'IGNORED', 'SUPPRESSED'))
);

CREATE INDEX idx_reminder_user_time ON reminder (user_id, trigger_at);
CREATE INDEX idx_reminder_plan ON reminder (plan_id);

COMMENT ON TABLE reminder IS '提醒触发器与投递结果（#46 骨架：Redis ZSET 延迟队列，先记录投递）';