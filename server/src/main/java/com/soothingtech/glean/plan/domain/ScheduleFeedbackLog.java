package com.soothingtech.glean.plan.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 排程隐性行为反馈日志，对应表 schedule_feedback_log（V17）。 */
@Entity
@Table(name = "schedule_feedback_log")
public class ScheduleFeedbackLog {

    public static final String ACTION_DRAG_MOVE = "DRAG_MOVE";
    public static final String ACTION_QUICK_NUDGE = "QUICK_NUDGE";
    public static final String ACTION_RESIZE_DURATION = "RESIZE_DURATION";
    public static final String ACTION_REOPEN_INBOX = "REOPEN_INBOX";
    public static final String ACTION_TASK_DONE = "TASK_DONE";

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "task_id")
    private UUID taskId;

    @Column(name = "plan_id")
    private UUID planId;

    @Column(name = "action_type", nullable = false, length = 32)
    private String actionType;

    @Column(name = "task_type", length = 16)
    private String taskType;

    @Column(name = "task_title", length = 60)
    private String taskTitle;

    @Column(name = "place_text", length = 120)
    private String placeText;

    @Column(name = "before_start")
    private OffsetDateTime beforeStart;

    @Column(name = "before_end")
    private OffsetDateTime beforeEnd;

    @Column(name = "after_start")
    private OffsetDateTime afterStart;

    @Column(name = "after_end")
    private OffsetDateTime afterEnd;

    @Column(name = "before_duration_min")
    private Integer beforeDurationMin;

    @Column(name = "after_duration_min")
    private Integer afterDurationMin;

    @Column(name = "deadline")
    private OffsetDateTime deadline;

    @Column(name = "deadline_lead_minutes")
    private Integer deadlineLeadMinutes;

    @Column(name = "prev_schedule_source", length = 16)
    private String prevScheduleSource;

    @Column(name = "summarized", nullable = false)
    private boolean summarized;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected ScheduleFeedbackLog() {
    }

    public ScheduleFeedbackLog(UUID userId,
                               UUID taskId,
                               UUID planId,
                               String actionType,
                               String taskType,
                               String taskTitle,
                               String placeText,
                               OffsetDateTime beforeStart,
                               OffsetDateTime beforeEnd,
                               OffsetDateTime afterStart,
                               OffsetDateTime afterEnd,
                               Integer beforeDurationMin,
                               Integer afterDurationMin,
                               OffsetDateTime deadline,
                               Integer deadlineLeadMinutes,
                               String prevScheduleSource) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.taskId = taskId;
        this.planId = planId;
        this.actionType = actionType;
        this.taskType = taskType;
        this.taskTitle = truncate(taskTitle, 60);
        this.placeText = truncate(placeText, 120);
        this.beforeStart = beforeStart;
        this.beforeEnd = beforeEnd;
        this.afterStart = afterStart;
        this.afterEnd = afterEnd;
        this.beforeDurationMin = beforeDurationMin;
        this.afterDurationMin = afterDurationMin;
        this.deadline = deadline;
        this.deadlineLeadMinutes = deadlineLeadMinutes;
        this.prevScheduleSource = prevScheduleSource;
        this.summarized = false;
        this.createdAt = OffsetDateTime.now();
    }

    public void markSummarized() {
        this.summarized = true;
    }

    private static String truncate(String raw, int maxCp) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) <= maxCp) {
            return trimmed;
        }
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, maxCp));
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getTaskId() {
        return taskId;
    }

    public UUID getPlanId() {
        return planId;
    }

    public String getActionType() {
        return actionType;
    }

    public String getTaskType() {
        return taskType;
    }

    public String getTaskTitle() {
        return taskTitle;
    }

    public String getPlaceText() {
        return placeText;
    }

    public OffsetDateTime getBeforeStart() {
        return beforeStart;
    }

    public OffsetDateTime getBeforeEnd() {
        return beforeEnd;
    }

    public OffsetDateTime getAfterStart() {
        return afterStart;
    }

    public OffsetDateTime getAfterEnd() {
        return afterEnd;
    }

    public Integer getBeforeDurationMin() {
        return beforeDurationMin;
    }

    public Integer getAfterDurationMin() {
        return afterDurationMin;
    }

    public OffsetDateTime getDeadline() {
        return deadline;
    }

    public Integer getDeadlineLeadMinutes() {
        return deadlineLeadMinutes;
    }

    public String getPrevScheduleSource() {
        return prevScheduleSource;
    }

    public boolean isSummarized() {
        return summarized;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
