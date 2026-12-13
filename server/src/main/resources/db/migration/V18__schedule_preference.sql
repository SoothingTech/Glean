-- V18: 用户显性排程设定表 & 排程批次快照模式扩展
-- 1. 新增 schedule_preference 表：持久化个人作息窗、避让时段、缓冲间隙、DDL分散、各类默认时长与护栏偏好（单一配置源）
-- 2. 扩展 schedule_batch_snapshot 表：新增 mode 字段（RULE / AI），统一支持快速规则排程与 AI 智能排程的一键撤回

CREATE TABLE IF NOT EXISTS schedule_preference (
    user_id     UUID PRIMARY KEY REFERENCES app_user (id) ON DELETE CASCADE,
    preferences JSONB       NOT NULL DEFAULT '{}'::jsonb,
    version     INTEGER     NOT NULL DEFAULT 0,
    updated_at  TIMESTAMPTZ NOT NULL DEFAULT now()
);

COMMENT ON TABLE schedule_preference IS '用户显性排程设定（同时驱动快速规则排程、AI 智能排程 Prompt 与硬校验护栏）';

ALTER TABLE schedule_batch_snapshot
    ADD COLUMN IF NOT EXISTS mode VARCHAR(16) NOT NULL DEFAULT 'AI';

ALTER TABLE schedule_batch_snapshot DROP CONSTRAINT IF EXISTS ck_snapshot_mode;
ALTER TABLE schedule_batch_snapshot
    ADD CONSTRAINT ck_snapshot_mode CHECK (mode IN ('RULE', 'AI'));

COMMENT ON COLUMN schedule_batch_snapshot.mode IS '排程批次来源模式：RULE(快速规则排程) / AI(AI 智能排程)';
