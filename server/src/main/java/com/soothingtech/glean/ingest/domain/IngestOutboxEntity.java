package com.soothingtech.glean.ingest.domain;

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

/** MessageIngested 本地消息表（Transactional Outbox，5.7.3.1 第 38 行） */
@Entity
@Table(name = "ingest_outbox")
public class IngestOutboxEntity {

    public static final String STATUS_PENDING = "PENDING";
    public static final String STATUS_SENT = "SENT";
    public static final String STATUS_FAILED = "FAILED";

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "event_id", nullable = false)
    private UUID eventId;

    @Column(name = "event_type", nullable = false, length = 64)
    private String eventType;

    @Column(name = "stream_key", nullable = false, length = 128)
    private String streamKey;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "payload", nullable = false)
    private Map<String, Object> payload = new LinkedHashMap<>();

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "attempts", nullable = false)
    private int attempts;

    @Column(name = "last_error", columnDefinition = "text")
    private String lastError;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "sent_at")
    private OffsetDateTime sentAt;

    protected IngestOutboxEntity() {
    }

    public IngestOutboxEntity(UUID eventId,
                              String eventType,
                              String streamKey,
                              Map<String, Object> payload) {
        this.id = UUID.randomUUID();
        this.eventId = eventId;
        this.eventType = eventType;
        this.streamKey = streamKey;
        this.payload = payload == null ? new LinkedHashMap<>() : new LinkedHashMap<>(payload);
        this.status = STATUS_PENDING;
        this.attempts = 0;
        this.createdAt = OffsetDateTime.now();
    }

    public void markSent() {
        this.status = STATUS_SENT;
        this.attempts += 1;
        this.lastError = null;
        this.sentAt = OffsetDateTime.now();
    }

    public void markRetryFailed(String error, int maxAttempts) {
        this.attempts += 1;
        this.lastError = error;
        if (this.attempts >= maxAttempts) {
            this.status = STATUS_FAILED;
        }
    }

    public UUID getId() {
        return id;
    }

    public UUID getEventId() {
        return eventId;
    }

    public String getEventType() {
        return eventType;
    }

    public String getStreamKey() {
        return streamKey;
    }

    public Map<String, Object> getPayload() {
        return payload;
    }

    public String getStatus() {
        return status;
    }

    public int getAttempts() {
        return attempts;
    }
}
