package com.soothingtech.glean.task.facade;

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
        String typeLabel,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        UUID placeId,
        String placeName,
        String placeText,
        String senderLabel,
        String note,
        String timePrecision,
        double confidence,
        String status,
        Map<String, Object> evidence,
        String degradedReason,
        int version,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        String aiOptimizeStatus,
        String aiOptimizeReason,
        boolean canRestoreOriginal
) {
}
