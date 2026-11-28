package com.soothingtech.glean.ingest.facade;

import com.soothingtech.glean.ingest.domain.SourceType;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 五种入口收敛后的统一消息 DTO（5.7.3.3 第 221—230 行）。
 */
public record IngestedMessage(
        UUID userId,
        SourceType sourceId,
        String conversationId,
        String senderId,
        String text,
        String attachmentKey,
        OffsetDateTime capturedAt
) {
}
