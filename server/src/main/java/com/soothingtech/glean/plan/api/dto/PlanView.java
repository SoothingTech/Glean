package com.soothingtech.glean.plan.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 排程方案视图（5.7.3.5 GET /plans）。追加任务分类/截止/地点摘要以支持多视图卡片与浮层展示。 */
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
        String sourceSnippet
) {
}
