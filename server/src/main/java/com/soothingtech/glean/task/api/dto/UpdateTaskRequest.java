package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * PATCH /api/v1/tasks/{id} 请求（5.7.3.4）。
 * 字段全部可选：null 表示不改；{@code clear} 列出需要显式清空的字段名
 * （windowStart / windowEnd / deadline / senderLabel / placeText / note）。
 */
public record UpdateTaskRequest(
        String title,
        String type,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        UUID placeId,
        String senderLabel,
        String placeText,
        String note,
        List<String> clear
) {
    /** 兼容既有 6 参调用（如批量改期） */
    public UpdateTaskRequest(String title,
                             String type,
                             OffsetDateTime windowStart,
                             OffsetDateTime windowEnd,
                             OffsetDateTime deadline,
                             UUID placeId) {
        this(title, type, windowStart, windowEnd, deadline, placeId, null, null, null, null);
    }
}
