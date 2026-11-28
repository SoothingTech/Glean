package com.soothingtech.glean.ingest.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface IngestAttachmentRepository extends JpaRepository<IngestAttachmentEntity, UUID> {

    Optional<IngestAttachmentEntity> findByUserIdAndAttachmentKey(UUID userId, String attachmentKey);

    List<IngestAttachmentEntity> findAllByUserIdAndFragmentIdOrderByCreatedAtAsc(UUID userId, UUID fragmentId);

    long countByUserId(UUID userId);
}
