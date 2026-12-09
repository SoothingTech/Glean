-- V7 任务中心（glean-task）：本地校园 POI 词典（#32 地点与 POI 对齐）
-- 只为地点对齐建表；不依赖任何外部地图服务，也不改 task 表既有列

CREATE TABLE poi (
    id         uuid PRIMARY KEY,
    user_id    uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    name       varchar(64) NOT NULL,
    aliases    jsonb       NOT NULL DEFAULT '[]'::jsonb,
    area       varchar(32),
    enabled    boolean     NOT NULL DEFAULT true,
    created_at timestamptz NOT NULL DEFAULT now(),
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT uq_poi_user_name UNIQUE (user_id, name),
    CONSTRAINT ck_poi_name_len CHECK (char_length(name) BETWEEN 1 AND 64)
);

CREATE INDEX idx_poi_user_enabled ON poi (user_id, enabled);

COMMENT ON TABLE poi IS '用户维度的本地地点词典（校园取件点、楼宇等），供 #32 地点对齐使用';
COMMENT ON COLUMN poi.aliases IS '别名数组，如 ["驿站","菜鸟"]；对齐时与 name 一起参与匹配';
COMMENT ON COLUMN poi.area IS '所在片区（校区/园区），可选，用于辅助区分别名相同的点';
