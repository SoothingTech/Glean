-- V13 采集接入：QQ 官方机器人登录凭据（采集页登录入口）
-- AppSecret 只保存 AES-GCM 密文；明文仅存在于进程内存，接口永不回显。
-- 与 ingest_source_state 的关系：本表回答「登录了什么」，连接状态仍由 ingest_source_state 记录。

CREATE TABLE qq_official_binding (
    user_id           uuid PRIMARY KEY,
    app_id            varchar(64)  NOT NULL,
    app_secret_cipher varchar(512) NOT NULL,
    app_secret_hint   varchar(16)  NOT NULL,
    bind_phone        varchar(32),
    updated_at        timestamptz  NOT NULL DEFAULT now(),
    CONSTRAINT fk_qq_official_binding_user
        FOREIGN KEY (user_id) REFERENCES app_user (id) ON DELETE CASCADE
);

COMMENT ON TABLE qq_official_binding IS 'QQ 官方机器人登录凭据（每个用户至多一条）';
COMMENT ON COLUMN qq_official_binding.app_secret_cipher IS 'AppSecret 的 AES-GCM 密文（IV 前缀 + Base64）';
COMMENT ON COLUMN qq_official_binding.app_secret_hint IS 'AppSecret 末四位，仅供界面确认，不可用于鉴权';
COMMENT ON COLUMN qq_official_binding.bind_phone IS '可选：事件归属手机号，仅作记录与展示';
