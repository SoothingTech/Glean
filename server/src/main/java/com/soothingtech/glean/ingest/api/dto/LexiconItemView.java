package com.soothingtech.glean.ingest.api.dto;

import java.util.List;
import java.util.UUID;

public record LexiconItemView(
        UUID id,
        String word,
        List<String> synonyms,
        String taskType,
        double weight
) {
}
