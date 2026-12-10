package com.soothingtech.glean.ingest.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface MessageFragmentRepository
        extends JpaRepository<MessageFragmentEntity, UUID>, JpaSpecificationExecutor<MessageFragmentEntity> {

    Optional<MessageFragmentEntity> findFirstByUserIdAndFingerprintAndCreatedAtAfterOrderByCreatedAtDesc(
            UUID userId, String fingerprint, OffsetDateTime after);

    Optional<MessageFragmentEntity> findByUserIdAndSourceIdAndExternalMsgId(
            UUID userId, SourceType sourceId, String externalMsgId);

    List<MessageFragmentEntity> findByUserIdAndConversationIdOrderByCapturedAtDesc(
            UUID userId, String conversationId, Pageable pageable);

    long countByUserId(UUID userId);

    long countByUserIdAndPrefilteredTrue(UUID userId);

    long countByUserIdAndPrefilteredFalse(UUID userId);

    long countByUserIdAndSourceId(UUID userId, SourceType sourceId);

    Optional<MessageFragmentEntity> findByIdAndUserId(UUID id, UUID userId);

    /** 批量取某用户的一批片段（视图批量溯源，避免 1+N） */
    List<MessageFragmentEntity> findByUserIdAndIdIn(UUID userId, java.util.Collection<UUID> ids);
}
