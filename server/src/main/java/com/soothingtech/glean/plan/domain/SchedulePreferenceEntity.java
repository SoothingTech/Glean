package com.soothingtech.glean.plan.domain;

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

/** 用户显性排程设定实体，对应表 schedule_preference（V18）。 */
@Entity
@Table(name = "schedule_preference")
public class SchedulePreferenceEntity {

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "preferences", nullable = false)
    private Map<String, Object> preferences = new LinkedHashMap<>();

    @Column(name = "version", nullable = false)
    private int version;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected SchedulePreferenceEntity() {
    }

    public SchedulePreferenceEntity(UUID userId, Map<String, Object> preferences) {
        this.userId = userId;
        this.preferences = preferences == null ? new LinkedHashMap<>() : new LinkedHashMap<>(preferences);
        this.version = 1;
        this.updatedAt = OffsetDateTime.now();
    }

    public void update(Map<String, Object> nextPreferences) {
        this.preferences = nextPreferences == null ? new LinkedHashMap<>() : new LinkedHashMap<>(nextPreferences);
        this.version += 1;
        this.updatedAt = OffsetDateTime.now();
    }

    public UUID getUserId() {
        return userId;
    }

    public Map<String, Object> getPreferences() {
        return preferences;
    }

    public int getVersion() {
        return version;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }
}
