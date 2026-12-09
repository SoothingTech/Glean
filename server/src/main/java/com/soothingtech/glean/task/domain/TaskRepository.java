package com.soothingtech.glean.task.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TaskRepository extends JpaRepository<TaskEntity, UUID> {

    Optional<TaskEntity> findByFragmentId(UUID fragmentId);

    Optional<TaskEntity> findByIdAndUserId(UUID id, UUID userId);

    List<TaskEntity> findByUserIdOrderByCreatedAtDescIdDesc(UUID userId, Pageable page);

    List<TaskEntity> findByUserIdAndStatusOrderByCreatedAtDescIdDesc(
            UUID userId, TaskStatus status, Pageable page);
}
