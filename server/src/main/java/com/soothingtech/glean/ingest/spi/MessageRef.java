package com.soothingtech.glean.ingest.spi;

import com.soothingtech.glean.ingest.domain.SourceType;

import java.util.UUID;

/** 适配器回调确认引用 */
public record MessageRef(
        SourceType sourceId,
        UUID userId,
        String externalMsgId,
        String conversationId
) {
}
