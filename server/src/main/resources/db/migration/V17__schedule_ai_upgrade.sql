-- V17: AI 智能排程与排程习惯自主学习
-- 1. 扩展 plan 表：记录排程来源（RULE / AI / MANUAL）与个性化 AI 排程说明
-- 2. 新增 schedule_feedback_log 表：静默采集改期/调时长/退回/提前完成等隐性反馈
-- 3. 新增 schedule_batch_snapshot 表：记录 AI 排程应用前的状态快照，支持一键撤回

ALTER TABLE plan
    ADD COLUMN IF NOT EXISTS schedule_source VARCHAR(16) NOT NULL DEFAULT 'RULE',
    ADD COLUMN IF NOT EXISTS ai_plan_reason  VARCHAR(300);

ALTER TABLE plan DROP CONSTRAINT IF EXISTS ck_plan_schedule_source;
ALTER TABLE plan
    ADD CONSTRAINT ck_plan_schedule_source
        CHECK (schedule_source IN ('RULE', 'AI', 'MANUAL'));

COMMENT ON COLUMN plan.schedule_source IS '排程来源：RULE(快速规则) / AI(智能排程) / MANUAL(手动改期或调时长)';
COMMENT ON COLUMN plan.ai_plan_reason IS 'AI 智能排程生成的个性化理由；规则排程与手动调整为 NULL';

CREATE TABLE IF NOT EXISTS schedule_feedback_log (
    id                    UUID PRIMARY KEY,
    user_id               UUID        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    task_id               UUID        REFERENCES task (id) ON DELETE SET NULL,
    plan_id               UUID,
    action_type           VARCHAR(32) NOT NULL,
    task_type             VARCHAR(16),
    task_title            VARCHAR(60),
    place_text            VARCHAR(120),
    before_start          TIMESTAMPTZ,
    before_end            TIMESTAMPTZ,
    after_start           TIMESTAMPTZ,
    after_end             TIMESTAMPTZ,
    before_duration_min   INTEGER,
    after_duration_min    INTEGER,
    deadline              TIMESTAMPTZ,
    deadline_lead_minutes INTEGER,
    prev_schedule_source  VARCHAR(16),
    summarized            BOOLEAN     NOT NULL DEFAULT false,
    created_at            TIMESTAMPTZ NOT NULL DEFAULT now(),
    CONSTRAINT ck_feedback_action CHECK (action_type IN (
        'DRAG_MOVE', 'QUICK_NUDGE', 'RESIZE_DURATION', 'REOPEN_INBOX', 'TASK_DONE'))
);

CREATE INDEX IF NOT EXISTS idx_feedback_user_unsummarized
    ON schedule_feedback_log (user_id, summarized, created_at DESC);
CREATE INDEX IF NOT EXISTS idx_feedback_user_recent
    ON schedule_feedback_log (user_id, created_at DESC);

COMMENT ON TABLE schedule_feedback_log IS '用户排程隐性反馈日志，用于统计层聚合与低频语义习惯提炼';

CREATE TABLE IF NOT EXISTS schedule_batch_snapshot (
    id             UUID PRIMARY KEY,
    user_id        UUID        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    summary        VARCHAR(300),
    matched_habits JSONB       NOT NULL DEFAULT '[]'::jsonb,
    snapshot_items JSONB       NOT NULL DEFAULT '[]'::jsonb,
    status         VARCHAR(16) NOT NULL DEFAULT 'APPLIED',
    created_at     TIMESTAMPTZ NOT NULL DEFAULT now(),
    rolled_back_at TIMESTAMPTZ,
    CONSTRAINT ck_snapshot_status CHECK (status IN ('APPLIED', 'ROLLED_BACK', 'SUPERSEDED'))
);

CREATE INDEX IF NOT EXISTS idx_snapshot_user_status_time
    ON schedule_batch_snapshot (user_id, status, created_at DESC);

COMMENT ON TABLE schedule_batch_snapshot IS 'AI 智能排程应用批次快照，支持应用后一键撤回至 AI 介入前状态';
