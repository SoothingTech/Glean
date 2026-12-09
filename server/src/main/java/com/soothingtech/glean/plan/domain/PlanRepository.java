package com.soothingtech.glean.plan.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

public interface PlanRepository extends JpaRepository<Plan, UUID> {

    List<Plan> findByUserIdAndSupersededByIsNullOrderByStartAtAsc(UUID userId);

    List<Plan> findByUserIdAndSupersededByIsNullAndStartAtLessThanAndEndAtGreaterThanOrderByStartAtAsc(
            UUID userId, OffsetDateTime to, OffsetDateTime from);

    Optional<Plan> findByTaskIdAndSupersededByIsNull(UUID taskId);

    Optional<Plan> findByIdAndUserIdAndSupersededByIsNull(UUID id, UUID userId);
}
