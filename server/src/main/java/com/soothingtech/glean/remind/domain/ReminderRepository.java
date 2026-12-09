package com.soothingtech.glean.remind.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface ReminderRepository extends JpaRepository<Reminder, UUID> {

    List<Reminder> findByUserIdAndTriggerAtBetweenOrderByTriggerAtAsc(
            UUID userId, OffsetDateTime from, OffsetDateTime to);

    List<Reminder> findByUserIdAndTaskIdOrderByTriggerAtAsc(UUID userId, UUID taskId);

    List<Reminder> findByPlanIdIn(java.util.Collection<UUID> planIds);

    List<Reminder> findByIdIn(java.util.Collection<UUID> ids);
}
