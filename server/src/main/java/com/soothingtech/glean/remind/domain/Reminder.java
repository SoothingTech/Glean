package com.soothingtech.glean.remind.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 提醒触发器，对应表 reminder（5.3.5）。 */
@Entity
@Table(name = "reminder")
public class Reminder {

    public static final String STATE_ARMED = "ARMED";
    public static final String STATE_SENT = "SENT";
    public static final String STATE_CANCELLED = "CANCELLED";

    public static final String RESULT_DELIVERED = "DELIVERED";
    public static final String RESULT_ACKED = "ACKED";
    public static final String RESULT_IGNORED = "IGNORED";
    /** 被抑制规则拦下：不发通知，只留记录（5.3.5） */
    public static final String RESULT_SUPPRESSED = "SUPPRESSED";

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "plan_id")
    private UUID planId;

    @Column(name = "task_id", nullable = false)
    private UUID taskId;

    @Column(name = "trigger_at", nullable = false)
    private OffsetDateTime triggerAt;

    @Column(name = "channel", nullable = false, length = 16)
    private String channel;

    @Column(name = "state", nullable = false, length = 16)
    private String state;

    @Column(name = "result", length = 32)
    private String result;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected Reminder() {
    }

    public Reminder(UUID userId, UUID planId, UUID taskId, OffsetDateTime triggerAt, String channel) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.planId = planId;
        this.taskId = taskId;
        this.triggerAt = triggerAt;
        this.channel = channel;
        this.state = STATE_ARMED;
        this.createdAt = OffsetDateTime.now();
    }

    /** 到点投递：ARMED → SENT，写入投递结果 */
    public void markSent(String result) {
        if (STATE_ARMED.equals(state)) {
            this.state = STATE_SENT;
            this.result = result == null ? RESULT_DELIVERED : result;
        }
    }

    public void markAcked(String result) {
        if (result != null && !result.isBlank()) {
            this.result = result;
        }
    }

    public void cancel() {
        if (STATE_ARMED.equals(state)) {
            this.state = STATE_CANCELLED;
        }
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getPlanId() {
        return planId;
    }

    public UUID getTaskId() {
        return taskId;
    }

    public OffsetDateTime getTriggerAt() {
        return triggerAt;
    }

    public String getChannel() {
        return channel;
    }

    public String getState() {
        return state;
    }

    public String getResult() {
        return result;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}