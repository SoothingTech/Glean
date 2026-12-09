-- V5 拆分 ingest_source_state.online：
--   enabled      授权授予 + 人工开关，仅用于门禁（E1004）
--   connected_at 最近一次真实连接/心跳，仅用于展示（CONNECTED / READY）
-- 历史数据：原 online 即「是否启用」，原 last_heartbeat_at 即最近连接时间

ALTER TABLE ingest_source_state RENAME COLUMN online TO enabled;
ALTER TABLE ingest_source_state ADD COLUMN connected_at timestamptz;

UPDATE ingest_source_state
SET connected_at = last_heartbeat_at
WHERE connected_at IS NULL AND last_heartbeat_at IS NOT NULL;

COMMENT ON COLUMN ingest_source_state.enabled IS '是否启用（授权授予 + 人工开关），E1004 门禁依据';
COMMENT ON COLUMN ingest_source_state.connected_at IS '最近一次真实连接/心跳时间，仅用于展示状态';
