package com.soothingtech.glean.plan.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 排程方案，对应表 plan（5.3.4 / 5.6.2）。 */
@Entity
@Table(name = "plan")
public class Plan {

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
        this(userId, taskId, startAt, endAt, reason, solver, 0);
    }

    /** 改期产生新版本：保留 version 递增，配合 superseded_by 形成历史链 */
    public Plan(UUID userId, UUID taskId, OffsetDateTime startAt, OffsetDateTime endAt,
                String reason, String solver, int version) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.taskId = taskId;
        this.startAt = startAt;
        this.endAt = endAt;
        this.reason = reason;
        this.solver = solver;
        this.version = version;
        this.createdAt = OffsetDateTime.now();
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
