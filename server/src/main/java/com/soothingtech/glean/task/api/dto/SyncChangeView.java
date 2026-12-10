package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/** 一条增量变更（5.7.3.7 `/sync/changes`）：客户端据此决定刷新哪些对象。 */
public record SyncChangeView(
        String kind,
        UUID id,
        String status,
        int version,
        OffsetDateTime updatedAt
) {
}
