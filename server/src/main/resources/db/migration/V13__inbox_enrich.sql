-- V13: 待办收件箱表单补全字段（发件人身份、自由地点文本、备注）
-- 全部可空，确保历史任务平滑兼容。

ALTER TABLE task
    ADD COLUMN IF NOT EXISTS sender_label VARCHAR(64),
    ADD COLUMN IF NOT EXISTS place_text   VARCHAR(120),
    ADD COLUMN IF NOT EXISTS note         VARCHAR(500);
