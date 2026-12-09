package com.soothingtech.glean.task.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.data.jpa.repository.JpaSpecificationExecutor;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface TaskRepository extends JpaRepository<Task, UUID>, JpaSpecificationExecutor<Task> {

    Optional<Task> findByIdAndUserId(UUID id, UUID userId);

    Optional<Task> findBySourceMessageId(UUID sourceMessageId);

    long countByUserId(UUID userId);

    List<Task> findByUserIdAndStatusOrderByCreatedAtDesc(UUID userId, TaskStatus status, Pageable pageable);

    /** 导出用：按用户取最近任务 */
    List<Task> findByUserIdOrderByCreatedAtDesc(UUID userId, Pageable pageable);
}
