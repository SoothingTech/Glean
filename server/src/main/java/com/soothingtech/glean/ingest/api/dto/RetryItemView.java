package com.soothingtech.glean.ingest.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

public record RetryItemView(
        UUID id,
        String sourceId,
        String errorCode,
        String errorMessage,
        int retryCount,
        int maxRetries,
        String status,
        OffsetDateTime nextRetryAt,
        OffsetDateTime createdAt
) {
}
