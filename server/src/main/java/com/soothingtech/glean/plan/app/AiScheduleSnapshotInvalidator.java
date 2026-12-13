package com.soothingtech.glean.plan.app;

import java.util.UUID;

/** 全量规则排程触发时使既有 AI 排程撤回快照失效的轻量契约接口。 */
public interface AiScheduleSnapshotInvalidator {

    void invalidateAppliedSnapshots(UUID userId);
}
