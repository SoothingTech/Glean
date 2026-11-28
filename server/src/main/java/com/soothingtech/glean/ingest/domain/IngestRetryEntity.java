package com.soothingtech.glean.ingest.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/** 回调失败退避重试记录，对应表 ingest_retry（5.3.2 第 193 行，最多 5 次） */
@Entity
@Table(name = "ingest_retry")
public class IngestRetryEntity {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SUCCEEDED = "SUCCEEDED";
    public static final String STATUS_DEAD = "DEAD";

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_id", nullable = false, length = 16)
    private SourceType sourceId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "raw_payload", nullable = false)
    private Map<String, Object> rawPayload = new LinkedHashMap<>();

    @Column(name = "error_code", length = 16)
    private String errorCode;

    @Column(name = "error_message", columnDefinition = "text")
    private String errorMessage;

    @Column(name = "retry_count", nullable = false)
    private int retryCount;

    @Column(name = "max_retries", nullable = false)
    private int maxRetries = 5;

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "next_retry_at", nullable = false)
    private OffsetDateTime nextRetryAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected IngestRetryEntity() {
    }

    public IngestRetryEntity(UUID userId,
                             SourceType sourceId,
                             Map<String, Object> rawPayload,
                             String errorCode,
                             String errorMessage) {
        OffsetDateTime now = OffsetDateTime.now();
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.sourceId = sourceId;
        this.rawPayload = rawPayload == null ? new LinkedHashMap<>() : new LinkedHashMap<>(rawPayload);
        this.errorCode = errorCode;
        this.errorMessage = errorMessage;
        this.retryCount = 0;
        this.maxRetries = 5;
        this.status = STATUS_PENDING;
        this.nextRetryAt = now.plusSeconds(30);
        this.createdAt = now;
        this.updatedAt = now;
    }

    public void markSucceeded() {
        this.status = STATUS_SUCCEEDED;
        this.updatedAt = OffsetDateTime.now();
    }

    public void recordFailure(String code, String message) {
        OffsetDateTime now = OffsetDateTime.now();
        this.retryCount += 1;
        this.errorCode = code;
        this.errorMessage = message;
        this.updatedAt = now;
        if (this.retryCount >= this.maxRetries) {
            this.status = STATUS_DEAD;
        } else {
            long delaySeconds = (long) Math.min(600, 30L * (1L << (this.retryCount - 1)));
            this.nextRetryAt = now.plusSeconds(delaySeconds);
        }
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public SourceType getSourceId() {
        return sourceId;
    }

    public Map<String, Object> getRawPayload() {
        return rawPayload;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public String getErrorMessage() {
        return errorMessage;
    }

    public int getRetryCount() {
        return retryCount;
    }

    public int getMaxRetries() {
        return maxRetries;
    }

    public String getStatus() {
        return status;
    }

    public OffsetDateTime getNextRetryAt() {
        return nextRetryAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
