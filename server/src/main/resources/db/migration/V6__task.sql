-- V6 任务中心最小骨架：task 表与撤销历史
-- 依据 docs/概要设计-初稿.md 5.3.3 与 docs/5.7.3接口设计.md 任务端点

CREATE TABLE task (
    id              uuid PRIMARY KEY,
    user_id         uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    fragment_id     uuid        NOT NULL REFERENCES message_fragment (id) ON DELETE CASCADE,
    type            varchar(16),
    status          varchar(16) NOT NULL,
    title           varchar(200) NOT NULL,
    window_start    timestamptz,
    window_end      timestamptz,
    deadline        timestamptz,
    time_precision  varchar(16),
    place_raw       varchar(200),
    place_poi       varchar(200),
    confidence      numeric(4,3) NOT NULL DEFAULT 0,
    evidence        jsonb       NOT NULL DEFAULT '{}'::jsonb,
    version         integer     NOT NULL DEFAULT 0,
    created_at      timestamptz NOT NULL DEFAULT now(),
    updated_at      timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_task_type CHECK (type IS NULL OR type IN ('取件', '缴费', '预约', '归还', '约定')),
    CONSTRAINT ck_task_status CHECK (status IN ('CANDIDATE', 'PENDING_CONFIRM', 'CONFIRMED', 'SCHEDULED', 'DONE', 'CANCELLED', 'EXPIRED')),
    CONSTRAINT ck_task_precision CHECK (time_precision IS NULL OR time_precision IN ('EXACT', 'WINDOW', 'UNKNOWN')),
    CONSTRAINT uq_task_fragment UNIQUE (fragment_id)
);

CREATE INDEX idx_task_user_status ON task (user_id, status, created_at DESC, id DESC);

CREATE TABLE task_revision (
    id         uuid PRIMARY KEY,
    task_id    uuid        NOT NULL REFERENCES task (id) ON DELETE CASCADE,
    patch      jsonb       NOT NULL DEFAULT '{}'::jsonb,
    undone_at  timestamptz,
    created_at timestamptz NOT NULL DEFAULT now()
);

CREATE INDEX idx_task_revision_task ON task_revision (task_id, created_at DESC);

COMMENT ON TABLE task IS '任务中心：由消息片段抽取而成的可执行事务';
COMMENT ON COLUMN task.evidence IS '字段级证据，存原文区间（Unicode 码位）与文本';
