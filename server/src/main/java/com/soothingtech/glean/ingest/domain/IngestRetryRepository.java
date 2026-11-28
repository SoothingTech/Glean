package com.soothingtech.glean.ingest.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IngestRetryRepository extends JpaRepository<IngestRetryEntity, UUID> {

    List<IngestRetryEntity> findByStatusAndNextRetryAtLessThanEqualOrderByNextRetryAtAsc(
            String status, OffsetDateTime now, Pageable pageable);

    List<IngestRetryEntity> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);

    Optional<IngestRetryEntity> findByIdAndUserId(UUID id, UUID userId);

    long countByUserIdAndStatus(UUID userId, String status);
}
