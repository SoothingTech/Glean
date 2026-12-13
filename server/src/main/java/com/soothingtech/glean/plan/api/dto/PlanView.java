package com.soothingtech.glean.plan.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 排程方案视图（5.7.3.5 GET /plans）。
 * V17 追加 scheduleSource / aiPlanReason / isFixed，供前端精准渲染 AI 排程说明与预览态锁定区分。
 */
public record PlanView(
        UUID id,
        UUID taskId,
        String title,
        OffsetDateTime start,
        OffsetDateTime end,
        String reason,
        String solver,
        int version,
        String taskType,
        String taskTypeLabel,
        OffsetDateTime deadline,
        String place,
        String taskStatus,
        Integer taskVersion,
        String sourceSnippet,
        String scheduleSource,
        String aiPlanReason,
        boolean isFixed
) {
}
