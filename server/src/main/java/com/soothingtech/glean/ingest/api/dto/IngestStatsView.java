package com.soothingtech.glean.ingest.api.dto;

public record IngestStatsView(
        long totalFragments,
        long acceptedFragments,
        long prefilterDroppedFragments,
        long encryptedAttachments,
        long pendingRetries,
        boolean prefilterEnabled
) {
}
