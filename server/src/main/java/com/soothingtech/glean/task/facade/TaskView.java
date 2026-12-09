package com.soothingtech.glean.task.facade;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** 供 view 模块投影的任务只读视图（不带来源原文，取原文直接走 {@code MessageQueryFacade}） */
public record TaskView(
        UUID id,
        UUID userId,
        UUID sourceMessageId,
        String title,
        String type,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        UUID placeId,
        String placeName,
        double confidence,
        String status,
        Map<String, Object> evidence,
        String degradedReason,
        int version,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt
) {
}
