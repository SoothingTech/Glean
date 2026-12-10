package com.soothingtech.glean.view.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 日历条目：任务在时间轴上的一次占位。
 *
 * <p>排程尚未落地（#41）时，用任务的 windowStart/windowEnd 兜底；
 * reason 留空占位，等排程理由（#44）接入后填充。
 */
public record CalendarItemView(
        UUID taskId,
        String title,
        String type,
        String status,
        OffsetDateTime start,
        OffsetDateTime end,
        OffsetDateTime deadline,
        double confidence,
        String reason
) {
}
