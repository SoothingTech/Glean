package com.soothingtech.glean.ingest.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 加密附件元数据，对应表 ingest_attachment（5.3.2 / 5.12.4） */
@Entity
@Table(name = "ingest_attachment")
public class IngestAttachmentEntity {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "fragment_id")
    private UUID fragmentId;

    @Column(name = "attachment_key", nullable = false, length = 255)
    private String attachmentKey;

    @Column(name = "original_filename", length = 255)
    private String originalFilename;

    @Column(name = "content_type", length = 128)
    private String contentType;

    @Column(name = "size_bytes", nullable = false)
    private long sizeBytes;

    @Column(name = "key_id", nullable = false, length = 32)
    private String keyId;

    @Column(name = "iv_base64", nullable = false, length = 32)
    private String ivBase64;

    @Column(name = "sha256", nullable = false, length = 64)
    private String sha256;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected IngestAttachmentEntity() {
    }

    public IngestAttachmentEntity(UUID userId,
                                  UUID fragmentId,
                                  String attachmentKey,
                                  String originalFilename,
                                  String contentType,
                                  long sizeBytes,
                                  String keyId,
                                  String ivBase64,
                                  String sha256) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.fragmentId = fragmentId;
        this.attachmentKey = attachmentKey;
        this.originalFilename = originalFilename;
        this.contentType = contentType;
        this.sizeBytes = sizeBytes;
        this.keyId = keyId;
        this.ivBase64 = ivBase64;
        this.sha256 = sha256;
        this.createdAt = OffsetDateTime.now();
    }

    public void bindFragment(UUID fragmentId) {
        this.fragmentId = fragmentId;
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

    public String getAttachmentKey() {
        return attachmentKey;
    }

    public String getOriginalFilename() {
        return originalFilename;
    }

    public String getContentType() {
        return contentType;
    }

    public long getSizeBytes() {
        return sizeBytes;
    }

    public String getKeyId() {
        return keyId;
    }

    public String getIvBase64() {
        return ivBase64;
    }

    public String getSha256() {
        return sha256;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
