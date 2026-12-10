package com.soothingtech.glean.remind.domain;

import org.springframework.data.jpa.repository.JpaRepository;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

public interface ReminderRepository extends JpaRepository<Reminder, UUID> {

    List<Reminder> findByUserIdAndTriggerAtBetweenOrderByTriggerAtAsc(
            UUID userId, OffsetDateTime from, OffsetDateTime to);

    List<Reminder> findByUserIdAndTaskIdOrderByTriggerAtAsc(UUID userId, UUID taskId);

    List<Reminder> findByIdIn(java.util.Collection<UUID> ids);

    /** 抑制规则用：某任务在区间内已「已投递」的提醒（用于每日上限与去重） */
    List<Reminder> findByTaskIdAndStateAndResultAndTriggerAtBetweenOrderByTriggerAtDesc(
            UUID taskId, String state, String result, OffsetDateTime from, OffsetDateTime to);

    /** 断线补发（#49）：已投递但尚未确认的提醒，按触发时间升序 */
    List<Reminder> findByUserIdAndStateAndResultAndTriggerAtAfterOrderByTriggerAtAsc(
            UUID userId, String state, String result, OffsetDateTime since);

    /** 对账：已到点但仍处于指定状态的提醒 */
    List<Reminder> findByTriggerAtLessThanEqualAndState(OffsetDateTime triggerAt, String state);
}