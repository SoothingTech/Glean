-- V7 排程引擎骨架（glean-plan）：方案、理由与版本
-- 依据 docs/概要设计-初稿.md 5.3.4 / 5.6.2 与 docs/5.7.3接口设计.md 5.7.3.5

CREATE TABLE plan (
    id            uuid PRIMARY KEY,
    user_id       uuid        NOT NULL REFERENCES app_user (id) ON DELETE CASCADE,
    task_id       uuid        NOT NULL REFERENCES task (id) ON DELETE CASCADE,
    start_at      timestamptz NOT NULL,
    end_at        timestamptz NOT NULL,
    reason        text,
    solver        varchar(16) NOT NULL,
    version       integer     NOT NULL DEFAULT 0,
    superseded_by uuid,
    created_at    timestamptz NOT NULL DEFAULT now(),
    CONSTRAINT ck_plan_order CHECK (end_at > start_at),
    CONSTRAINT ck_plan_solver CHECK (solver IN ('GREEDY', 'CP_SAT')),
    -- 自引用外键必须可延迟：重排时先 UPDATE 旧行为「被取代」、再 INSERT 新行，
    -- 立即校验会因为新行尚未存在而失败
    CONSTRAINT fk_plan_superseded_by FOREIGN KEY (superseded_by)
        REFERENCES plan (id) ON DELETE SET NULL DEFERRABLE INITIALLY DEFERRED
);

-- 一个任务同时只有一条「当前」方案；旧版本保留但被 superseded_by 指走
CREATE UNIQUE INDEX uq_plan_task_current ON plan (task_id) WHERE superseded_by IS NULL;
CREATE INDEX idx_plan_user_start ON plan (user_id, start_at);
CREATE INDEX idx_plan_task ON plan (task_id, created_at DESC);
-- 历史链按被取代指针回查；删除方案时需要
CREATE INDEX idx_plan_superseded_by ON plan (superseded_by);

COMMENT ON TABLE plan IS '排程结果：任务在时间轴上的一次占位（#41 骨架，先由贪心求解器产出）';