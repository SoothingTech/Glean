package com.soothingtech.glean.view.api.dto;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 收件箱条目：任务的可展示投影，附带来源原文供对照。
 * 原文来自 message_fragment，任务详情本身不带原文。
 */
public record InboxItemView(
        UUID taskId,
        String title,
        String type,
        String status,
        double confidence,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        Map<String, Object> evidence,
        String sourceText,
        int version,
        OffsetDateTime createdAt
) {
}
