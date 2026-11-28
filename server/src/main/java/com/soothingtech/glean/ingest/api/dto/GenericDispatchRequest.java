package com.soothingtech.glean.ingest.api.dto;

import java.time.OffsetDateTime;
import java.util.Map;

public record GenericDispatchRequest(
        String sourceType,
        String channel,
        String externalMsgId,
        String conversationId,
        String senderId,
        String text,
        OffsetDateTime capturedAt,
        Map<String, Object> attributes,
        String clientRequestId
) {
}
