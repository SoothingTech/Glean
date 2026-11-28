-- V4 移除 L4 授权级别（全链路收敛为 L0–L3），图片/音频手动投递在 L1 下即可使用
-- 严格不修改已执行的 V1 / V2 / V3 历史迁移脚本

-- 1. 迁移动态业务数据：将已有 L4 降级收敛为 L3
UPDATE consent
SET level = 'L3', updated_at = now()
WHERE level = 'L4';

UPDATE ingest_consent_watermark
SET level = 'L3', updated_at = now()
WHERE level = 'L4';

-- V1 app_user.lvl 默认值为 10（对应 JWT lvl），若历史存有数值 4 一并收敛为 3
UPDATE app_user
SET lvl = 3, updated_at = now()
WHERE lvl = 4;

-- 2. 更新 CHECK 约束仅允许 L0–L3
ALTER TABLE consent DROP CONSTRAINT IF EXISTS ck_consent_level;
ALTER TABLE consent ADD CONSTRAINT ck_consent_level CHECK (level IN ('L0', 'L1', 'L2', 'L3'));

ALTER TABLE ingest_consent_watermark DROP CONSTRAINT IF EXISTS ck_watermark_level;
ALTER TABLE ingest_consent_watermark ADD CONSTRAINT ck_watermark_level CHECK (level IN ('L0', 'L1', 'L2', 'L3'));

COMMENT ON TABLE consent IS '授权级别与范围；累进式（L0-L3），L3 必然含 L2 能力';
