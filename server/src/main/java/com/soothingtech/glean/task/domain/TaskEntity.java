package com.soothingtech.glean.task.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Convert;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 任务中心的任务实体，对应表 task（5.3.3 / 5.7.3 任务端点）。 */
@Entity
@Table(name = "task")
public class TaskEntity {

    /** 标题最大长度，与表定义一致 */
    private static final int TITLE_MAX = 200;

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "fragment_id", nullable = false)
    private UUID fragmentId;

    @Convert(converter = TaskTypeConverter.class)
    @Column(name = "type", length = 16)
    private TaskType type;

    @Enumerated(EnumType.STRING)
    @Column(name = "status", nullable = false, length = 16)
    private TaskStatus status;

    @Column(name = "title", nullable = false, length = TITLE_MAX)
    private String title;

    @Column(name = "window_start")
    private OffsetDateTime windowStart;

    @Column(name = "window_end")
    private OffsetDateTime windowEnd;

    @Column(name = "deadline")
    private OffsetDateTime deadline;

    @Column(name = "time_precision", length = 16)
    private String timePrecision;

    @Column(name = "place_raw", length = 200)
    private String placeRaw;

    @Column(name = "place_poi", length = 200)
    private String placePoi;

    @Column(name = "confidence", nullable = false, precision = 4, scale = 3)
    private BigDecimal confidence = BigDecimal.ZERO;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "evidence", nullable = false)
    private Map<String, Object> evidence = new LinkedHashMap<>();

    @Column(name = "version", nullable = false)
    private int version;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected TaskEntity() {
    }

    private TaskEntity(UUID userId, UUID fragmentId, String title) {
        this.userId = userId;
        this.fragmentId = fragmentId;
        this.title = title;
    }

    /**
     * 骨架阶段的建法：字段原样搬运，不做抽取。
     * 标题取原文前 TITLE_MAX 个字符，状态为候选，置信度为 0。
     */
    public static TaskEntity skeleton(UUID userId, UUID fragmentId, String text, OffsetDateTime capturedAt) {
        OffsetDateTime now = OffsetDateTime.now();
        TaskEntity task = new TaskEntity(userId, fragmentId, truncate(text));
        task.id = UUID.randomUUID();
        task.status = TaskStatus.CANDIDATE;
        task.confidence = BigDecimal.ZERO;
        task.evidence = new LinkedHashMap<>();
        task.version = 0;
        task.createdAt = now;
        task.updatedAt = now;
        return task;
    }

    private static String truncate(String text) {
        String value = text == null ? "" : text.strip();
        return value.length() <= TITLE_MAX ? value : value.substring(0, TITLE_MAX);
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public UUID getFragmentId() {
        return fragmentId;
    }

    public TaskType getType() {
        return type;
    }

    public TaskStatus getStatus() {
        return status;
    }

    public String getTitle() {
        return title;
    }

    public OffsetDateTime getWindowStart() {
        return windowStart;
    }

    public OffsetDateTime getWindowEnd() {
        return windowEnd;
    }

    public OffsetDateTime getDeadline() {
        return deadline;
    }

    public String getTimePrecision() {
        return timePrecision;
    }

    public String getPlaceRaw() {
        return placeRaw;
    }

    public String getPlacePoi() {
        return placePoi;
    }

    public BigDecimal getConfidence() {
        return confidence;
    }

    public Map<String, Object> getEvidence() {
        return evidence;
    }

    public int getVersion() {
        return version;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
