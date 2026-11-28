package com.soothingtech.glean.ingest.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IngestSourceStateRepository
        extends JpaRepository<IngestSourceStateEntity, IngestSourceStateEntity.SourceStateId> {

    List<IngestSourceStateEntity> findByUserId(UUID userId);

    Optional<IngestSourceStateEntity> findByUserIdAndSourceId(UUID userId, SourceType sourceId);
}
