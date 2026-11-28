package com.soothingtech.glean.ingest.api.dto;

import java.time.OffsetDateTime;

/** 手动投递请求（JSON 模式，5.7.3.3） */
public record ManualIngestRequest(
        String text,
        String channel,
        String conversationId,
        String senderId,
        OffsetDateTime capturedAt,
        String clientRequestId
) {
}
