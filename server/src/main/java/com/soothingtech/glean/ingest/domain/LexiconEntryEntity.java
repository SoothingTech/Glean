package com.soothingtech.glean.ingest.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

/** 校园领域初筛词典条目，对应表 lexicon_entry（5.6.2） */
@Entity
@Table(name = "lexicon_entry")
public class LexiconEntryEntity {

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "word", nullable = false, length = 64)
    private String word;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "synonyms", nullable = false)
    private List<String> synonyms = new ArrayList<>();

    @Column(name = "task_type", nullable = false, length = 16)
    private String taskType;

    @Column(name = "weight", nullable = false, precision = 3, scale = 2)
    private BigDecimal weight;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    protected LexiconEntryEntity() {
    }

    public UUID getId() {
        return id;
    }

    public String getWord() {
        return word;
    }

    public List<String> getSynonyms() {
        return synonyms;
    }

    public String getTaskType() {
        return taskType;
    }

    public BigDecimal getWeight() {
        return weight;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }
}
