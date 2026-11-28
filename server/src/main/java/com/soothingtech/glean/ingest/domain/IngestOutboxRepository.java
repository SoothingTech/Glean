package com.soothingtech.glean.ingest.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.UUID;

public interface IngestOutboxRepository extends JpaRepository<IngestOutboxEntity, UUID> {

    List<IngestOutboxEntity> findByStatusOrderByCreatedAtAsc(String status, Pageable pageable);
}
