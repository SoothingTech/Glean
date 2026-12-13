package com.soothingtech.glean.plan.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface ScheduleBatchSnapshotRepository extends JpaRepository<ScheduleBatchSnapshot, UUID> {

    Optional<ScheduleBatchSnapshot> findFirstByUserIdAndStatusOrderByCreatedAtDesc(UUID userId, String status);

    List<ScheduleBatchSnapshot> findByUserIdAndStatus(UUID userId, String status);

    Optional<ScheduleBatchSnapshot> findByIdAndUserId(UUID id, UUID userId);
}
