-- V16: 待办信箱 AI 自动优化状态、优化理由与规则快照（支持一键还原与幂等防重）

ALTER TABLE task
    ADD COLUMN IF NOT EXISTS ai_optimize_status VARCHAR(16) NOT NULL DEFAULT 'NONE',
    ADD COLUMN IF NOT EXISTS ai_optimize_reason VARCHAR(200),
    ADD COLUMN IF NOT EXISTS raw_snapshot       JSONB;

ALTER TABLE task
    DROP CONSTRAINT IF EXISTS ck_task_ai_optimize_status;

ALTER TABLE task
    ADD CONSTRAINT ck_task_ai_optimize_status
        CHECK (ai_optimize_status IN ('NONE', 'PENDING', 'DONE', 'FAILED'));

CREATE INDEX IF NOT EXISTS idx_task_user_ai_status
    ON task (user_id, ai_optimize_status)
    WHERE ai_optimize_status IN ('PENDING', 'FAILED');

COMMENT ON COLUMN task.ai_optimize_status IS 'AI 优化状态：NONE / PENDING / DONE / FAILED';
COMMENT ON COLUMN task.ai_optimize_reason IS 'AI 优化简短理由或失败降级提示';
COMMENT ON COLUMN task.raw_snapshot IS '首次 AI 优化前的规则抽取字段快照，用于一键还原';
