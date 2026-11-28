package com.soothingtech.glean.ingest.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.UUID;

public interface IngestConsentWatermarkRepository extends JpaRepository<IngestConsentWatermarkEntity, UUID> {
}
