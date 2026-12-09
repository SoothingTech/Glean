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

/**
 * 用户维度的消息源适配器状态（5.7.3.3 GET /ingest/sources）。
 *
 * <p>字段语义刻意分开，避免一个布尔同时承担「启用」与「已连接」：
 * <ul>
 *   <li>{@code enabled}：授权授予 + 人工开关，<b>只用于门禁</b>（E1004）</li>
 *   <li>{@code connectedAt}：最近一次真实连接/心跳，<b>只用于展示</b></li>
 * </ul>
 * 没有连接通道的来源（微信 iLink 等）永远只有 enabled 状态，展示为「已启用」而非「运行中」。
 */
@Entity
@Table(name = "ingest_source_state")
@IdClass(IngestSourceStateEntity.SourceStateId.class)
public class IngestSourceStateEntity {

    /** 展示用：连接超过这个时长没有刷新即视为「未连接」 */
    public static final Duration CONNECTION_WINDOW = Duration.ofSeconds(90);

    @Id
    @Column(name = "user_id", nullable = false)
    private UUID userId;

    @Id
    @Enumerated(EnumType.STRING)
    @Column(name = "source_id", nullable = false, length = 16)
    private SourceType sourceId;

    @Column(name = "enabled", nullable = false)
    private boolean enabled;

    @Column(name = "connected_at")
    private OffsetDateTime connectedAt;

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

    public IngestSourceStateEntity(UUID userId, SourceType sourceId, boolean enabled, String statusNote) {
        this.userId = userId;
        this.sourceId = sourceId;
        this.enabled = enabled;
        this.statusNote = statusNote;
        this.updatedAt = OffsetDateTime.now();
    }

    /** 启停：只动 enabled 与备注，不伪造连接时间 */
    public void setEnabled(boolean enabled, String note) {
        this.enabled = enabled;
        this.statusNote = note;
        this.updatedAt = OffsetDateTime.now();
    }

    /** 真实连接建立（WS 握手成功） */
    public void markConnected() {
        OffsetDateTime now = OffsetDateTime.now();
        this.connectedAt = now;
        this.lastHeartbeatAt = now;
        this.statusNote = "已连接";
        this.updatedAt = now;
    }

    /** 连接断开（最后一个会话关闭） */
    public void markDisconnected(String note) {
        this.connectedAt = null;
        this.statusNote = note;
        this.updatedAt = OffsetDateTime.now();
    }

    /** 收到一条消息：既是消息时间，也是连接存活的证据 */
    public void touchMessage(OffsetDateTime capturedAt) {
        OffsetDateTime now = OffsetDateTime.now();
        this.lastMessageAt = capturedAt == null ? now : capturedAt;
        this.lastHeartbeatAt = now;
        // 只有存在连接通道的来源，收消息才能作为「已连接」的证据；
        // 微信/手动/通知只有「启用」概念，停在 READY。
        if (sourceId.hasConnectionChannel()) {
            this.connectedAt = now;
        }
        this.updatedAt = now;
    }

    /** 启动时清理：进程重启必然断开所有连接 */
    public void clearConnection() {
        this.connectedAt = null;
        this.updatedAt = OffsetDateTime.now();
    }

    public UUID getUserId() {
        return userId;
    }

    public SourceType getSourceId() {
        return sourceId;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public OffsetDateTime getConnectedAt() {
        return connectedAt;
    }

    /** 当前是否处于「已连接」展示态；可注入时间便于测试 */
    public boolean isConnectedAt(OffsetDateTime now) {
        return connectedAt != null && !connectedAt.isBefore(now.minus(CONNECTION_WINDOW));
    }

    public boolean isConnectedNow() {
        return isConnectedAt(OffsetDateTime.now());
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
            if (this == o) {
                return true;
            }
            if (!(o instanceof SourceStateId other)) {
                return false;
            }
            return Objects.equals(userId, other.userId) && sourceId == other.sourceId;
        }

        @Override
        public int hashCode() {
            return Objects.hash(userId, sourceId);
        }
    }
}
