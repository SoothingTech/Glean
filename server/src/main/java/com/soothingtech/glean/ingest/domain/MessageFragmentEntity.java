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

/** 采集收敛后的消息片段，对应表 message_fragment（5.6.2 / 5.7.3.3） */
@Entity
@Table(name = "message_fragment")
public class MessageFragmentEntity {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "source_id", nullable = false, length = 16)
    private SourceType sourceId;

    @Column(name = "conversation_id", length = 64)
    private String conversationId;

    @Column(name = "sender_id", length = 64)
    private String senderId;

    @Column(name = "text", nullable = false, columnDefinition = "text")
    private String text;

    @Column(name = "fingerprint", nullable = false, length = 80)
    private String fingerprint;

    @Column(name = "attachment_key", length = 255)
    private String attachmentKey;

    @Column(name = "prefiltered", nullable = false)
    private boolean prefiltered;

    @Column(name = "truncated", nullable = false)
    private boolean truncated;

    @Column(name = "external_msg_id", length = 128)
    private String externalMsgId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "metadata", nullable = false)
    private Map<String, Object> metadata = new LinkedHashMap<>();

    @Column(name = "captured_at", nullable = false)
    private OffsetDateTime capturedAt;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected MessageFragmentEntity() {
    }

    public MessageFragmentEntity(UUID id,
                                 UUID userId,
                                 SourceType sourceId,
                                 String conversationId,
                                 String senderId,
                                 String text,
                                 String fingerprint,
                                 String attachmentKey,
                                 boolean prefiltered,
                                 boolean truncated,
                                 String externalMsgId,
                                 Map<String, Object> metadata,
                                 OffsetDateTime capturedAt) {
        this.id = id == null ? UUID.randomUUID() : id;
        this.userId = userId;
        this.sourceId = sourceId;
        this.conversationId = conversationId;
        this.senderId = senderId;
        this.text = text;
        this.fingerprint = fingerprint;
        this.attachmentKey = attachmentKey;
        this.prefiltered = prefiltered;
        this.truncated = truncated;
        this.externalMsgId = externalMsgId;
        this.metadata = metadata == null ? new LinkedHashMap<>() : new LinkedHashMap<>(metadata);
        this.capturedAt = capturedAt == null ? OffsetDateTime.now() : capturedAt;
        this.createdAt = OffsetDateTime.now();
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

    public String getConversationId() {
        return conversationId;
    }

    public String getSenderId() {
        return senderId;
    }

    public String getText() {
        return text;
    }

    public String getFingerprint() {
        return fingerprint;
    }

    public String getAttachmentKey() {
        return attachmentKey;
    }

    public boolean isPrefiltered() {
        return prefiltered;
    }

    public boolean isTruncated() {
        return truncated;
    }

    public String getExternalMsgId() {
        return externalMsgId;
    }

    public Map<String, Object> getMetadata() {
        return metadata;
    }

    public OffsetDateTime getCapturedAt() {
        return capturedAt;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
