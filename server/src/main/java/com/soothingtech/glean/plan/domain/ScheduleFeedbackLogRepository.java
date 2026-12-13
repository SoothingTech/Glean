package com.soothingtech.glean.plan.domain;

import org.springframework.data.domain.Pageable;
import org.springframework.data.jpa.repository.JpaRepository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface ScheduleFeedbackLogRepository extends JpaRepository<ScheduleFeedbackLog, UUID> {

    long countByUserIdAndSummarizedFalse(UUID userId);

    long countByUserId(UUID userId);

    List<ScheduleFeedbackLog> findByUserIdAndCreatedAtAfterOrderByCreatedAtDesc(
            UUID userId, OffsetDateTime since, Pageable pageable);

    List<ScheduleFeedbackLog> findByUserIdAndSummarizedFalseOrderByCreatedAtDesc(
            UUID userId, Pageable pageable);

    List<ScheduleFeedbackLog> findByUserIdAndTaskIdAndCreatedAtAfterOrderByCreatedAtDesc(
            UUID userId, UUID taskId, OffsetDateTime since);
}
