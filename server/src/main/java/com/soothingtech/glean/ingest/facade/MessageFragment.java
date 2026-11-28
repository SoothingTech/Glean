package com.soothingtech.glean.ingest.facade;

import com.soothingtech.glean.ingest.domain.SourceType;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/** 供 task / view 溯源的消息片段只读视图（5.7.3.3 第 249—252 行） */
public record MessageFragment(
        UUID id,
        UUID userId,
        SourceType sourceId,
        String conversationId,
        String senderId,
        String text,
        String fingerprint,
        String attachmentKey,
        boolean prefiltered,
        boolean truncated,
        Map<String, Object> metadata,
        OffsetDateTime capturedAt,
        OffsetDateTime createdAt
) {
}
