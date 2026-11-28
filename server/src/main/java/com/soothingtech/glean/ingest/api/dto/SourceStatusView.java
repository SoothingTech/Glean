package com.soothingtech.glean.ingest.api.dto;

import java.time.OffsetDateTime;

/** 数据源适配器在线状态（5.7.3.3 GET /ingest/sources） */
public record SourceStatusView(
        String sourceId,
        String label,
        String requiredLevel,
        boolean authorized,
        boolean online,
        String status,
        String statusMessage,
        Integer whitelistCount,
        long fragmentCount,
        OffsetDateTime lastMessageAt,
        OffsetDateTime lastHeartbeatAt
) {
}
