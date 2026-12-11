-- V12 采集接入：新增 QQ 官方机器人来源（由 DSH 等桥接进程转发 Gateway 事件）
-- 只放宽 source_id 的 CHECK，不改字段类型；枚举契约见 docs/contract/enums.json。
-- 注意：QQ_OFFICIAL 与 QQ（OneBot）是两条独立通道，openid 与 QQ 群号不是同一 id 空间。

ALTER TABLE message_fragment DROP CONSTRAINT ck_fragment_source_id;
ALTER TABLE message_fragment
    ADD CONSTRAINT ck_fragment_source_id
        CHECK (source_id IN ('QQ', 'QQ_OFFICIAL', 'WECHAT', 'MANUAL', 'NOTIFY'));

ALTER TABLE ingest_source_state DROP CONSTRAINT ck_source_state_id;
ALTER TABLE ingest_source_state
    ADD CONSTRAINT ck_source_state_id
        CHECK (source_id IN ('QQ', 'QQ_OFFICIAL', 'WECHAT', 'MANUAL', 'NOTIFY'));

COMMENT ON COLUMN message_fragment.source_id IS
    '消息来源 code：QQ / QQ_OFFICIAL / WECHAT / MANUAL / NOTIFY（见 enums.json）';
