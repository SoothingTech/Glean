package com.soothingtech.glean.ingest.domain;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

import java.io.Serializable;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Objects;
import java.util.UUID;

/** 用户维度的消息源适配器在线状态（5.7.3.3 GET /ingest/sources） */
@Entity
@Table(name = "ingest_source_state")
@IdClass(IngestSourceStateEntity.SourceStateId.class)
public class IngestSourceStateEntity {

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Id
    @Enumerated(EnumType.STRING)
    @Column(name = "source_id", nullable = false, length = 16)
    private SourceType sourceId;

    @Column(name = "online", nullable = false)
    private boolean online;

    @Column(name = "last_heartbeat_at")
    private OffsetDateTime lastHeartbeatAt;

    @Column(name = "last_message_at")
    private OffsetDateTime lastMessageAt;

    @Column(name = "status_note", length = 128)
    private String statusNote;

    @Column(name = "updated_at", nullable = false)
    private OffsetDateTime updatedAt;

    protected IngestSourceStateEntity() {
    }

    public IngestSourceStateEntity(UUID userId, SourceType sourceId, boolean online, String statusNote) {
        OffsetDateTime now = OffsetDateTime.now();
        this.userId = userId;
        this.sourceId = sourceId;
        this.online = online;
        this.statusNote = statusNote;
        this.updatedAt = now;
    }

    public void setOnline(boolean online, String note) {
        OffsetDateTime now = OffsetDateTime.now();
        this.online = online;
        this.statusNote = note;
        if (online) {
            this.lastHeartbeatAt = now;
        }
        this.updatedAt = now;
    }

    /**
     * 只标记「已授权/就绪」，<b>不</b>伪造心跳时间。
     * 用于授权恢复这类并非真实连接的时刻，避免让「已授权未连接」看起来像刚心跳过。
     */
    public void markReady(String note) {
        this.online = true;
        this.statusNote = note;
        this.updatedAt = OffsetDateTime.now();
    }

    public void touchMessage(OffsetDateTime capturedAt) {
        OffsetDateTime now = OffsetDateTime.now();
        this.lastMessageAt = capturedAt == null ? now : capturedAt;
        this.lastHeartbeatAt = now;
        this.updatedAt = now;
    }

    public UUID getUserId() {
        return userId;
    }

    public SourceType getSourceId() {
        return sourceId;
    }

    /**
     * 机器人来源的心跳超时窗口：超过这个时长没有心跳即视为离线。
     * OneBot 心跳通常 5–30 秒一次，留 3 倍余量。
     */
    public static final Duration ONLINE_WINDOW = Duration.ofSeconds(90);

    /** 数据库里记录的原始状态，不代表此刻仍在线；对外判定请用 {@link #isOnlineNow()}。 */
    public boolean isOnline() {
        return online;
    }

    /**
     * 按心跳时间判定「此刻是否在线」。
     *
     * <p>非机器人来源（手动投递、通知上报）不存在心跳概念，只看 recorded 标志；
     * 机器人来源则要求最近一次心跳落在 {@link #ONLINE_WINDOW} 之内，
     * 否则视为离线——这样客户端断开后无需额外定时任务即可自然降级。
     */
    public boolean isOnlineNow() {
        return isOnlineAt(OffsetDateTime.now());
    }

    /** 可注入当前时间的判定，便于测试。 */
    public boolean isOnlineAt(OffsetDateTime now) {
        if (!online) {
            return false;
        }
        if (!sourceId.usesHeartbeat()) {
            // 无心跳通道的来源（微信、QQ-HTTP）只看 recorded 标志，空闲不等同于离线
            return true;
        }
        // 有心跳通道但从未收到心跳（例如刚授权、尚未连接）：按「已授权未连接」处理
        if (lastHeartbeatAt == null) {
            return false;
        }
        return !lastHeartbeatAt.isBefore(now.minus(ONLINE_WINDOW));
    }

    public OffsetDateTime getLastHeartbeatAt() {
        return lastHeartbeatAt;
    }

    public OffsetDateTime getLastMessageAt() {
        return lastMessageAt;
    }

    public String getStatusNote() {
        return statusNote;
    }

    public OffsetDateTime getUpdatedAt() {
        return updatedAt;
    }

    public static class SourceStateId implements Serializable {
        private UUID userId;
        private SourceType sourceId;

        public SourceStateId() {
        }

        public SourceStateId(UUID userId, SourceType sourceId) {
            this.userId = userId;
            this.sourceId = sourceId;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) return true;
            if (!(o instanceof SourceStateId that)) return false;
            return Objects.equals(userId, that.userId) && sourceId == that.sourceId;
        }

        @Override
        public int hashCode() {
            return Objects.hash(userId, sourceId);
        }
    }
}
