package com.soothingtech.glean.task.api.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.UUID;

/** 任务列表项（列表不含 evidence / source / plan，见 5.7.3.4） */
public record TaskListItemView(
        UUID id,
        String title,
        String type,
        String typeLabel,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        UUID placeId,
        String placeName,
        BigDecimal confidence,
        String status,
        String statusLabel,
        String timePrecision,
        String degradedReason,
        int version,
        UUID sourceMessageId,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        String aiOptimizeStatus,
        String aiOptimizeReason,
        boolean canRestoreOriginal
) {
}
