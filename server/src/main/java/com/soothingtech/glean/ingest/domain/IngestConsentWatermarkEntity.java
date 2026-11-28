package com.soothingtech.glean.ingest.domain;

import com.soothingtech.glean.account.domain.ConsentLevel;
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

/** ConsentChanged 事件消费水位，防止 Redis Stream 乱序旧事件覆盖新授权（5.7.3.2 第 177 行） */
@Entity
@Table(name = "ingest_consent_watermark")
public class IngestConsentWatermarkEntity {

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Enumerated(EnumType.STRING)
    @Column(name = "level", nullable = false, length = 2)
    private ConsentLevel level;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "scope", nullable = false)
    private Map<String, Object> scope = new LinkedHashMap<>();

    @Column(name = "changed_at", nullable = false)
    private OffsetDateTime changedAt;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected IngestConsentWatermarkEntity() {
    }

    public IngestConsentWatermarkEntity(UUID userId,
                                        ConsentLevel level,
                                        Map<String, Object> scope,
                                        OffsetDateTime changedAt) {
        this.userId = userId;
        this.level = level;
        this.scope = scope == null ? new LinkedHashMap<>() : new LinkedHashMap<>(scope);
        this.changedAt = changedAt;
        this.updatedAt = OffsetDateTime.now();
    }

    public boolean acceptIfNewer(ConsentLevel newLevel, Map<String, Object> newScope, OffsetDateTime eventChangedAt) {
        if (this.changedAt != null && eventChangedAt.isBefore(this.changedAt)) {
            return false;
        }
        this.level = newLevel;
        this.scope = newScope == null ? new LinkedHashMap<>() : new LinkedHashMap<>(newScope);
        this.changedAt = eventChangedAt;
        this.updatedAt = OffsetDateTime.now();
        return true;
    }

    public UUID getUserId() {
        return userId;
    }

    public ConsentLevel getLevel() {
        return level;
    }

    public Map<String, Object> getScope() {
        return scope;
    }

    public OffsetDateTime getChangedAt() {
        return changedAt;
    }
}
