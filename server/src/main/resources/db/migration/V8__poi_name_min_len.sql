-- V8 任务中心（glean-task）：POI 词条最小长度约束（#32 返修 B1）
-- 背景：V7 的 ck_poi_name_len 允许 1 字名，导致「门」「楼」这类单字词条无差别命中，
--       原文「明天去南门取快递」会因词条「门」被判成 UNIQUE 命中。
-- 本迁移只改 CHECK 约束，不动字段类型，也不改 V7。

-- 1. 处理已存在的单字名数据。
--    注意：CHECK 约束不区分 enabled，只停用（enabled=false）不足以让新约束通过，
--    必须让 name 本身满足 >= 2，否则 ADD CONSTRAINT 会失败。
--    做法：把单字名重写为带后缀的形式并停用，保留行以便运营改名为正式地名后重新启用。
UPDATE poi
   SET name       = name || '（待补全）',
       enabled    = false,
       updated_at = now()
 WHERE char_length(name) < 2;

-- 2. 收窄约束：name 长度改为 2..64。
--    先加新约束再删旧约束，任何一步失败都不会留下"无约束"的中间态。
ALTER TABLE poi ADD CONSTRAINT ck_poi_name_len_v8 CHECK (char_length(name) BETWEEN 2 AND 64);
ALTER TABLE poi DROP CONSTRAINT IF EXISTS ck_poi_name_len;
ALTER TABLE poi RENAME CONSTRAINT ck_poi_name_len_v8 TO ck_poi_name_len;

COMMENT ON TABLE poi IS
    '用户维度的本地地点词典（校园取件点、楼宇等），供地点对齐使用；name 至少 2 个字（V8）';
