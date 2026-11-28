package com.soothingtech.glean.ingest.api.dto;

import com.soothingtech.glean.ingest.facade.IngestResult;

import java.util.List;

public record BatchIngestResult(
        int total,
        int acceptedCount,
        int dedupedCount,
        int prefilterDroppedCount,
        int scopeFilteredCount,
        List<IngestResult> items
) {
}
