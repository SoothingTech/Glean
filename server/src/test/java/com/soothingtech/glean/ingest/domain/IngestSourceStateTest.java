package com.soothingtech.glean.ingest.domain;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 心跳超时判定（#36 缺口修复）：机器人来源超过窗口没有心跳即视为离线，
 * 非机器人来源只认 recorded 标志。
 */
class IngestSourceStateTest {

    private static IngestSourceStateEntity qq(boolean online) {
        IngestSourceStateEntity e = new IngestSourceStateEntity(UUID.randomUUID(), SourceType.QQ, online, "test");
        if (online) {
            e.setOnline(true, "heartbeat");   // 刷新 lastHeartbeatAt
        }
        return e;
    }

    @Test
    void botStaysOnlineInsideWindow() {
        IngestSourceStateEntity e = qq(true);
        assertThat(e.isOnlineAt(OffsetDateTime.now())).isTrue();
        assertThat(e.isOnlineAt(OffsetDateTime.now().plusSeconds(60))).isTrue();
    }

    @Test
    void botGoesOfflineAfterWindow() {
        IngestSourceStateEntity e = qq(true);
        OffsetDateTime later = OffsetDateTime.now().plus(IngestSourceStateEntity.ONLINE_WINDOW).plusSeconds(5);
        assertThat(e.isOnlineAt(later)).isFalse();
    }

    @Test
    void manuallyOfflineStaysOffline() {
        IngestSourceStateEntity e = qq(false);
        assertThat(e.isOnlineNow()).isFalse();
    }

    @Test
    void nonBotSourceIgnoresHeartbeatWindow() {
        IngestSourceStateEntity e = new IngestSourceStateEntity(UUID.randomUUID(), SourceType.MANUAL, true, "manual");
        OffsetDateTime muchLater = OffsetDateTime.now().plusDays(30);
        assertThat(e.isOnlineAt(muchLater)).isTrue();
    }
}
