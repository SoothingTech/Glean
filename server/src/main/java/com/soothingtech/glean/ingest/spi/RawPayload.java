package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** 适配器原始输入载荷（5.7.3.3 第 198—204 行） */
public record RawPayload(
        SourceType sourceId,
        UUID userId,
        String channel,
        String externalMsgId,
        String conversationId,
        String senderId,
        String text,
        String attachmentKey,
        OffsetDateTime capturedAt,
        Map<String, Object> attributes
) {
}
