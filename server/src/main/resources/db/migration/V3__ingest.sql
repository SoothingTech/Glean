-- V3 采集接入（glean-ingest）：消息片段、校园词典、加密附件元数据、Outbox、失败重试、适配器状态与撤回水位
-- 依据 docs/概要设计-初稿.md 5.3.2 / 5.6.2 / 5.12.2 与 docs/5.7.3接口设计.md 5.7.3.3 / 5.7.3.10

CREATE TABLE message_fragment (
    id              uuid PRIMARY KEY,
    user_id         uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    source_id       varchar(16) NOT NULL,
    conversation_id varchar(64),
    sender_id       varchar(64),
    text            text        NOT NULL CHECK (char_length(text) <= 500),
    -- 指纹算法 v1: "fp:v1:" + hex(sha256(...)) 共 70 字符，放宽至 varchar(80) 并按 5.7.3.10 将唯一约束降为时间窗普通索引
    fingerprint     varchar(80) NOT NULL,
    attachment_key  varchar(255),
    prefiltered     boolean     NOT NULL DEFAULT true,
    truncated       boolean     NOT NULL DEFAULT false,
    external_msg_id varchar(128),
    metadata        jsonb       NOT NULL DEFAULT '{}'::jsonb,
    captured_at     timestamptz NOT NULL,
    created_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_fragment_source_id CHECK (source_id IN ('QQ', 'WECHAT', 'MANUAL', 'NOTIFY'))
);

-- 5.7.3.10：uq_fragment_fp 从唯一约束降为普通索引，支撑 5 分钟时间窗去重
CREATE INDEX idx_fragment_fp_window ON message_fragment (user_id, fingerprint, created_at DESC);
CREATE INDEX idx_fragment_user_time ON message_fragment (user_id, captured_at DESC, id DESC);
CREATE INDEX idx_fragment_user_conv ON message_fragment (user_id, conversation_id, captured_at DESC);
-- 机器人回调幂等（OneBot message_id / iLink msgid）
CREATE UNIQUE INDEX uq_fragment_ext_msg ON message_fragment (user_id, source_id, external_msg_id)
    WHERE external_msg_id IS NOT NULL;

COMMENT ON TABLE message_fragment IS '采集接入收敛后的统一消息片段';

CREATE TABLE lexicon_entry (
    id         uuid PRIMARY KEY,
    word       varchar(64)   NOT NULL,
    synonyms   jsonb         NOT NULL DEFAULT '[]'::jsonb,
    task_type  varchar(16)   NOT NULL,
    weight     numeric(3, 2) NOT NULL DEFAULT 1.00,
    enabled    boolean       NOT NULL DEFAULT true,
    created_at timestamptz   NOT NULL DEFAULT now(),
    CONSTRAINT uq_lexicon_word UNIQUE (word),
    CONSTRAINT ck_lexicon_type CHECK (task_type IN ('取件', '缴费', '预约', '归还', '约定'))
);

COMMENT ON TABLE lexicon_entry IS '校园与生活领域规则初筛词典（Trie）';

CREATE TABLE ingest_attachment (
    id                uuid PRIMARY KEY,
    user_id           uuid         NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    fragment_id       uuid         REFERENCES message_fragment (id) ON DELETE CASCADE,
    attachment_key    varchar(255) NOT NULL UNIQUE,
    original_filename varchar(255),
    content_type      varchar(128),
    size_bytes        bigint       NOT NULL,
    key_id            varchar(32)  NOT NULL,
    iv_base64         varchar(32)  NOT NULL,
    sha256            varchar(64)  NOT NULL,
    created_at        timestamptz  NOT NULL DEFAULT now()
);

CREATE INDEX idx_attachment_user ON ingest_attachment (user_id, created_at DESC);

COMMENT ON TABLE ingest_attachment IS 'AES-GCM 加密存储的截图/语音等附件元数据';

CREATE TABLE ingest_outbox (
    id         uuid PRIMARY KEY,
    event_id   uuid         NOT NULL UNIQUE,
    event_type varchar(64)  NOT NULL,
    stream_key varchar(128) NOT NULL,
    payload    jsonb        NOT NULL,
    status     varchar(16)  NOT NULL DEFAULT 'PENDING',
    attempts   int          NOT NULL DEFAULT 0,
    last_error text,
    created_at timestamptz  NOT NULL DEFAULT now(),
    sent_at    timestamptz,
    CONSTRAINT ck_ingest_outbox_status CHECK (status IN ('PENDING', 'SENT', 'FAILED'))
);

CREATE INDEX idx_ingest_outbox_pending ON ingest_outbox (status, created_at) WHERE status = 'PENDING';

COMMENT ON TABLE ingest_outbox IS 'MessageIngested 领域事件本地消息表（Transactional Outbox）';

CREATE TABLE ingest_retry (
    id            uuid PRIMARY KEY,
    user_id       uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    source_id     varchar(16) NOT NULL,
    raw_payload   jsonb       NOT NULL,
    error_code    varchar(16),
    error_message text,
    retry_count   int         NOT NULL DEFAULT 0,
    max_retries   int         NOT NULL DEFAULT 5,
    status        varchar(16) NOT NULL DEFAULT 'PENDING',
    next_retry_at timestamptz NOT NULL DEFAULT now(),
    created_at    timestamptz NOT NULL DEFAULT now(),
    updated_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_ingest_retry_status CHECK (status IN ('PENDING', 'SUCCEEDED', 'DEAD'))
);

CREATE INDEX idx_ingest_retry_due ON ingest_retry (status, next_retry_at) WHERE status = 'PENDING';

COMMENT ON TABLE ingest_retry IS '采集回调失败退避重试表（最多 5 次）';

CREATE TABLE ingest_source_state (
    user_id           uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    source_id         varchar(16) NOT NULL,
    online            boolean     NOT NULL DEFAULT true,
    last_heartbeat_at timestamptz,
    last_message_at   timestamptz,
    status_note       varchar(128),
    updated_at        timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (user_id, source_id),
    CONSTRAINT ck_source_state_id CHECK (source_id IN ('QQ', 'WECHAT', 'MANUAL', 'NOTIFY'))
);

COMMENT ON TABLE ingest_source_state IS '用户维度的消息源适配器在线状态';

CREATE TABLE ingest_consent_watermark (
    user_id    uuid PRIMARY KEY REFERENCES app_user (id) ON DELETE CASCADE,
    level      varchar(2)  NOT NULL,
    scope      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    changed_at timestamptz NOT NULL,
    updated_at timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_watermark_level CHECK (level IN ('L0', 'L1', 'L2', 'L3', 'L4'))
);

COMMENT ON TABLE ingest_consent_watermark IS 'ConsentChanged 事件消费水位，防止乱序旧事件覆盖新授权';

-- 预置校园与初入职场高频待办词典（5.3.2 / 5.6.2）
INSERT INTO lexicon_entry (id, word, synonyms, task_type, weight) VALUES
    (gen_random_uuid(), '取件', '["取快递","拿快递","代取","驿站取件","领包裹"]', '取件', 1.00),
    (gen_random_uuid(), '取件码', '["提货码","取货码","凭码"]', '取件', 1.00),
    (gen_random_uuid(), '菜鸟驿站', '["驿站","丰巢","快递柜","近邻宝","兔喜","妈妈驿站"]', '取件', 0.95),
    (gen_random_uuid(), '快递', '["包裹","快件","韵达","中通","圆通","申通","顺丰","京东物流"]', '取件', 0.90),
    (gen_random_uuid(), '领取', '["领书","领材料","领物资","发放"]', '取件', 0.85),
    (gen_random_uuid(), '缴费', '["交费","付款","充值","续费","补缴"]', '缴费', 1.00),
    (gen_random_uuid(), '电费', '["水费","水电费","网费","宽带费","燃气费","暖气费"]', '缴费', 0.95),
    (gen_random_uuid(), '校园卡', '["饭卡","一卡通","学生卡","门禁卡"]', '缴费', 0.85),
    (gen_random_uuid(), '班费', '["学费","住宿费","党费","团费","报名费","医保"]', '缴费', 0.95),
    (gen_random_uuid(), '预约', '["挂号","抢号","约诊","申领"]', '预约', 1.00),
    (gen_random_uuid(), '体检', '["校医院","复查","核酸","接种","疫苗"]', '预约', 0.95),
    (gen_random_uuid(), '面试', '["笔试","复试","宣讲会","答辩","测评"]', '预约', 0.95),
    (gen_random_uuid(), '报修', '["维修","检修","宿管报修"]', '预约', 0.85),
    (gen_random_uuid(), '归还', '["还书","还器材","交还","退还","归位"]', '归还', 1.00),
    (gen_random_uuid(), '图书馆', '["借阅","到期","续借","超期"]', '归还', 0.90),
    (gen_random_uuid(), '器材', '["物资","钥匙","工牌","实验服","投影仪"]', '归还', 0.85),
    (gen_random_uuid(), '开会', '["班会","组会","例会","讨论","碰头","研讨"]', '约定', 0.95),
    (gen_random_uuid(), '值日', '["打扫","查寝","签到","打卡","点名"]', '约定', 0.90),
    (gen_random_uuid(), '提交', '["上交","截止","DDL","交作业","报送","汇总","填表","报名"]', '约定', 0.90),
    (gen_random_uuid(), '打印', '["印刷","装订","盖章","复印"]', '约定', 0.80);
