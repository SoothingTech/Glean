package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * PATCH /api/v1/tasks/{id} 请求（5.7.3.4）。
 * 字段全部可选：null 表示不改；时间语义为空集合表示"清空"暂不支持，留给后续切片。
 */
public record UpdateTaskRequest(
        String title,
        String type,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        UUID placeId
) {
}
