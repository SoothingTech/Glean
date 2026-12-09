package com.soothingtech.glean.ingest.domain;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 心跳超时判定（#36 缺口修复）：机器人来源超过窗口没有心跳即视为离线，
 * 从未收到心跳的机器人来源同样按离线处理；非机器人来源只认 recorded 标志。
 */
class IngestSourceStateTest {

    private static IngestSourceStateEntity bot(boolean recordedOnline, boolean heartbeat) {
        IngestSourceStateEntity e = new IngestSourceStateEntity(UUID.randomUUID(), SourceType.QQ, recordedOnline, "test");
        if (heartbeat) {
            e.setOnline(true, "heartbeat");   // 刷新 lastHeartbeatAt
        }
        return e;
    }

    @Test
    void botStaysOnlineInsideWindow() {
        IngestSourceStateEntity e = bot(true, true);
        assertThat(e.isOnlineAt(OffsetDateTime.now())).isTrue();
        assertThat(e.isOnlineAt(OffsetDateTime.now().plusSeconds(60))).isTrue();
    }

    @Test
    void windowBoundaryIsInclusive() {
        IngestSourceStateEntity e = bot(true, true);
        OffsetDateTime heartbeat = e.getLastHeartbeatAt();
        assertThat(e.isOnlineAt(heartbeat.plus(IngestSourceStateEntity.ONLINE_WINDOW))).isTrue();
        assertThat(e.isOnlineAt(heartbeat.plus(IngestSourceStateEntity.ONLINE_WINDOW).plusSeconds(1))).isFalse();
    }

    @Test
    void botGoesOfflineAfterWindow() {
        IngestSourceStateEntity e = bot(true, true);
        OffsetDateTime later = OffsetDateTime.now().plus(IngestSourceStateEntity.ONLINE_WINDOW).plusSeconds(5);
        assertThat(e.isOnlineAt(later)).isFalse();
    }

    @Test
    void botWithoutHeartbeatIsOffline() {
        // 授权后由 consent 消费者创建、尚未连接的正常初始状态
        IngestSourceStateEntity e = bot(true, false);
        assertThat(e.isOnlineAt(OffsetDateTime.now())).isFalse();
    }

    @Test
    void manuallyOfflineStaysOffline() {
        IngestSourceStateEntity e = bot(false, false);
        assertThat(e.isOnlineNow()).isFalse();
    }

    @Test
    void nonBotSourceIgnoresHeartbeatWindow() {
        IngestSourceStateEntity e = new IngestSourceStateEntity(UUID.randomUUID(), SourceType.MANUAL, true, "manual");
        OffsetDateTime muchLater = OffsetDateTime.now().plusDays(30);
        assertThat(e.isOnlineAt(muchLater)).isTrue();
    }
}
