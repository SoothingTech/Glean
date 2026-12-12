package com.soothingtech.glean.task.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.util.Collection;
import java.util.List;
import java.util.UUID;

public interface TaskMergedSourceRepository extends JpaRepository<TaskMergedSource, UUID> {

    boolean existsByMessageId(UUID messageId);

    List<TaskMergedSource> findByTaskIdInOrderByMergedAtAsc(Collection<UUID> taskIds);
}
