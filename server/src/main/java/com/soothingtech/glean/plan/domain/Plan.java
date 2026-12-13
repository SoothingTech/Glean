package com.soothingtech.glean.plan.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 排程方案，对应表 plan（5.3.4 / 5.6.2，V17 扩展 schedule_source 与 ai_plan_reason）。 */
@Entity
@Table(name = "plan")
public class Plan {

    public static final String SOURCE_RULE = "RULE";
    public static final String SOURCE_AI = "AI";
    public static final String SOURCE_MANUAL = "MANUAL";

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "task_id", nullable = false)
    private UUID taskId;

    @Column(name = "start_at", nullable = false)
    private OffsetDateTime startAt;

    @Column(name = "end_at", nullable = false)
    private OffsetDateTime endAt;

    @Column(name = "reason", columnDefinition = "text")
    private String reason;

    @Column(name = "solver", nullable = false, length = 16)
    private String solver;

    /** 排程来源：RULE / AI / MANUAL（V17） */
    @Column(name = "schedule_source", nullable = false, length = 16)
    private String scheduleSource = SOURCE_RULE;

    /** 仅当 schedule_source = AI 时的个性化中文排程说明（V17） */
    @Column(name = "ai_plan_reason", length = 300)
    private String aiPlanReason;

    @Column(name = "version", nullable = false)
    private int version;

    /** 被哪条新方案取代；null 表示当前有效 */
    @Column(name = "superseded_by")
    private UUID supersededBy;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected Plan() {
    }

    public Plan(UUID userId, UUID taskId, OffsetDateTime startAt, OffsetDateTime endAt,
                String reason, String solver) {
        this(userId, taskId, startAt, endAt, reason, solver, 0, SOURCE_RULE, null);
    }

    /** 改期产生新版本：保留 version 递增，配合 superseded_by 形成历史链 */
    public Plan(UUID userId, UUID taskId, OffsetDateTime startAt, OffsetDateTime endAt,
                String reason, String solver, int version) {
        this(userId, taskId, startAt, endAt, reason, solver, version, SOURCE_RULE, null);
    }

    public Plan(UUID userId, UUID taskId, OffsetDateTime startAt, OffsetDateTime endAt,
                String reason, String solver, int version,
                String scheduleSource, String aiPlanReason) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.taskId = taskId;
        this.startAt = startAt;
        this.endAt = endAt;
        this.reason = reason;
        this.solver = solver;
        this.version = version;
        this.scheduleSource = normalizeSource(scheduleSource);
        this.aiPlanReason = SOURCE_AI.equals(this.scheduleSource) ? aiPlanReason : null;
        this.createdAt = OffsetDateTime.now();
    }

    public static String normalizeSource(String raw) {
        if (raw == null || raw.isBlank()) {
            return SOURCE_RULE;
        }
        return switch (raw.trim().toUpperCase()) {
            case SOURCE_AI -> SOURCE_AI;
            case SOURCE_MANUAL -> SOURCE_MANUAL;
            default -> SOURCE_RULE;
        };
    }

    /** 被新方案取代：保留旧行，指向新行 */
    public void supersede(UUID byPlanId) {
        this.supersededBy = byPlanId;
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

    public OffsetDateTime getStartAt() {
        return startAt;
    }

    public OffsetDateTime getEndAt() {
        return endAt;
    }

    public String getReason() {
        return reason;
    }

    public String getSolver() {
        return solver;
    }

    public String getScheduleSource() {
        return scheduleSource == null ? SOURCE_RULE : scheduleSource;
    }

    public String getAiPlanReason() {
        return aiPlanReason;
    }

    public int getVersion() {
        return version;
    }

    public UUID getSupersededBy() {
        return supersededBy;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
