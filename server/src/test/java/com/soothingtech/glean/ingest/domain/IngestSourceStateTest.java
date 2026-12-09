package com.soothingtech.glean.ingest.domain;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 来源状态语义：enabled 只用于门禁，connectedAt 只用于展示。
 */
class IngestSourceStateTest {

    private static IngestSourceStateEntity qq(boolean enabled) {
        return new IngestSourceStateEntity(UUID.randomUUID(), SourceType.QQ, enabled, "test");
    }

    @Test
    void newlyCreatedSourceIsEnabledButNotConnected() {
        IngestSourceStateEntity e = qq(true);
        assertThat(e.isEnabled()).isTrue();
        assertThat(e.isConnectedNow()).isFalse();
    }

    @Test
    void markConnectedMakesItConnected() {
        IngestSourceStateEntity e = qq(true);
        e.markConnected();
        assertThat(e.isConnectedNow()).isTrue();
    }

    @Test
    void connectionExpiresAfterWindow() {
        IngestSourceStateEntity e = qq(true);
        e.markConnected();
        OffsetDateTime later = OffsetDateTime.now()
                .plus(IngestSourceStateEntity.CONNECTION_WINDOW).plusSeconds(5);
        assertThat(e.isConnectedAt(later)).isFalse();
    }

    @Test
    void markDisconnectedClearsConnectionButKeepsEnabled() {
        IngestSourceStateEntity e = qq(true);
        e.markConnected();
        e.markDisconnected("连接已断开");
        assertThat(e.isConnectedNow()).isFalse();
        assertThat(e.isEnabled()).isTrue();
    }

    @Test
    void disableDoesNotTouchConnection() {
        IngestSourceStateEntity e = qq(true);
        e.markConnected();
        e.setEnabled(false, "已停用");
        assertThat(e.isEnabled()).isFalse();
        assertThat(e.isConnectedNow()).isTrue();   // 连接事实仍在，只是被停用
    }

    @Test
    void messageTouchProvesConnection() {
        IngestSourceStateEntity e = qq(true);
        e.touchMessage(OffsetDateTime.now());
        assertThat(e.isConnectedNow()).isTrue();
    }

    @Test
    void clearConnectionOnRestart() {
        IngestSourceStateEntity e = qq(true);
        e.markConnected();
        e.clearConnection();
        assertThat(e.isConnectedNow()).isFalse();
    }
}
