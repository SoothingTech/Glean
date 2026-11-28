package com.soothingtech.glean.ingest.api.dto;

public record UpdateSourceStatusRequest(
        boolean online,
        String note
) {
}
