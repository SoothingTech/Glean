package com.soothingtech.glean.plan.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;
import org.hibernate.annotations.JdbcTypeCode;
import org.hibernate.type.SqlTypes;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** AI 智能排程应用批次快照，对应表 schedule_batch_snapshot（V17）。 */
@Entity
@Table(name = "schedule_batch_snapshot")
public class ScheduleBatchSnapshot {

    public static final String STATUS_APPLIED = "APPLIED";
    public static final String STATUS_ROLLED_BACK = "ROLLED_BACK";
    public static final String STATUS_SUPERSEDED = "SUPERSEDED";

    public static final String MODE_RULE = "RULE";
    public static final String MODE_AI = "AI";

    @Id
    @Column(name = "id", nullable = false)
    private UUID id;

    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Column(name = "summary", length = 300)
    private String summary;

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "matched_habits", nullable = false)
    private List<String> matchedHabits = new ArrayList<>();

    @JdbcTypeCode(SqlTypes.JSON)
    @Column(name = "snapshot_items", nullable = false)
    private List<Map<String, Object>> snapshotItems = new ArrayList<>();

    @Column(name = "status", nullable = false, length = 16)
    private String status;

    @Column(name = "mode", nullable = false, length = 16)
    private String mode = MODE_AI;

    @Column(name = "created_at", nullable = false)
    private OffsetDateTime createdAt;

    @Column(name = "rolled_back_at")
    private OffsetDateTime rolledBackAt;

    protected ScheduleBatchSnapshot() {
    }

    public ScheduleBatchSnapshot(UUID userId,
                                 String summary,
                                 List<String> matchedHabits,
                                 List<Map<String, Object>> snapshotItems) {
        this(userId, MODE_AI, summary, matchedHabits, snapshotItems);
    }

    public ScheduleBatchSnapshot(UUID userId,
                                 String mode,
                                 String summary,
                                 List<String> matchedHabits,
                                 List<Map<String, Object>> snapshotItems) {
        this.id = UUID.randomUUID();
        this.userId = userId;
        this.mode = MODE_RULE.equalsIgnoreCase(mode) ? MODE_RULE : MODE_AI;
        this.summary = truncate(summary, 300);
        this.matchedHabits = matchedHabits == null ? new ArrayList<>() : new ArrayList<>(matchedHabits);
        this.snapshotItems = snapshotItems == null ? new ArrayList<>() : new ArrayList<>(snapshotItems);
        this.status = STATUS_APPLIED;
        this.createdAt = OffsetDateTime.now();
    }

    public void markRolledBack() {
        this.status = STATUS_ROLLED_BACK;
        this.rolledBackAt = OffsetDateTime.now();
    }

    public void markSuperseded() {
        this.status = STATUS_SUPERSEDED;
    }

    private static String truncate(String raw, int maxCp) {
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        if (trimmed.codePointCount(0, trimmed.length()) <= maxCp) {
            return trimmed;
        }
        return trimmed.substring(0, trimmed.offsetByCodePoints(0, maxCp));
    }

    public UUID getId() {
        return id;
    }

    public UUID getUserId() {
        return userId;
    }

    public String getSummary() {
        return summary;
    }

    public List<String> getMatchedHabits() {
        return matchedHabits;
    }

    public List<Map<String, Object>> getSnapshotItems() {
        return snapshotItems;
    }

    public String getStatus() {
        return status;
    }

    public String getMode() {
        return mode == null ? MODE_AI : mode;
    }

    public OffsetDateTime getCreatedAt() {
        return createdAt;
    }

    public OffsetDateTime getRolledBackAt() {
        return rolledBackAt;
    }
}
