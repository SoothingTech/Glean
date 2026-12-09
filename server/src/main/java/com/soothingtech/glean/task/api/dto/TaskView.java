package com.soothingtech.glean.task.api.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 任务视图。列表接口不带 sourceText（为 null），详情接口附带来源原文。
 */
public record TaskView(
        UUID id,
        UUID fragmentId,
        String type,
        String status,
        String title,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        String timePrecision,
        String placeRaw,
        String placePoi,
        BigDecimal confidence,
        Map<String, Object> evidence,
        int version,
        OffsetDateTime createdAt,
        String sourceText
) {
}
