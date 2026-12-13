package com.soothingtech.glean.task.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 任务变更修订记录，对应表 task_revision（溯源与撤销依据） */
@Entity
@Table(name = "task_revision")
public class TaskRevision {

 /** 取值契约见 {@link TaskRevisionAction}（只增不改） */
    public static final String ACTION_CREATED = TaskRevisionAction.CREATED.code();
    public static final String ACTION_UPDATED = TaskRevisionAction.UPDATED.code();
    public static final String ACTION_CONFIRMED = TaskRevisionAction.CONFIRMED.code();
    public static final String ACTION_SCHEDULED = TaskRevisionAction.SCHEDULED.code();
    public static final String ACTION_DONE = TaskRevisionAction.DONE.code();
    public static final String ACTION_CANCELLED = TaskRevisionAction.CANCELLED.code();
    public static final String ACTION_UNDONE = TaskRevisionAction.UNDONE.code();
    public static final String ACTION_REOPENED = TaskRevisionAction.REOPENED.code();
    public static final String ACTION_AI_OPTIMIZED = TaskRevisionAction.AI_OPTIMIZED.code();
    public static final String ACTION_AI_RESTORED = TaskRevisionAction.AI_RESTORED.code();

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "task_id", nullable = false)
    private UUID taskId;

    @Column(name = "version", nullable = false)
    private int version;

    @Column(name = "action", nullable = false, length = 32)
    private String action;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "before", nullable = false)
    private Map<String, Object> before = new LinkedHashMap<>();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "after", nullable = false)
    private Map<String, Object> after = new LinkedHashMap<>();

    @Column(name = "actor", length = 64)
    private String actor;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected TaskRevision() {
    }

    public TaskRevision(UUID taskId,
                        int version,
                        String action,
                        Map<String, Object> before,
                        Map<String, Object> after,
                        String actor) {
        this.id = UUID.randomUUID();
        this.taskId = taskId;
        this.version = version;
        this.action = action;
        this.before = before == null ? new LinkedHashMap<>() : new LinkedHashMap<>(before);
        this.after = after == null ? new LinkedHashMap<>() : new LinkedHashMap<>(after);
        this.actor = actor;
        this.createdAt = OffsetDateTime.now();
    }

    public UUID getId() {
        return id;
    }

    public UUID getTaskId() {
        return taskId;
    }

    public int getVersion() {
        return version;
    }

    public String getAction() {
        return action;
    }

    public Map<String, Object> getBefore() {
        return before;
    }

    public Map<String, Object> getAfter() {
        return after;
    }

    public String getActor() {
        return actor;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}