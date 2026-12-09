package com.soothingtech.glean.ingest.api;

import org.junit.jupiter.api.Test;

import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/** 会话表：只有首个连接与最后一个断开才影响来源状态。 */
class LiveSessionRegistryTest {

    private final LiveSessionRegistry registry = new LiveSessionRegistry();
    private final UUID user = UUID.randomUUID();

    @Test
    void firstSessionIsReportedAsFirst() {
        assertThat(registry.register(user, "s1")).isTrue();
        assertThat(registry.liveSessionCount(user)).isEqualTo(1);
    }

    @Test
    void additionalSessionsAreNotFirst() {
        registry.register(user, "s1");
        assertThat(registry.register(user, "s2")).isFalse();
        assertThat(registry.liveSessionCount(user)).isEqualTo(2);
    }

    @Test
    void onlyLastUnregisterReportsEmpty() {
        registry.register(user, "s1");
        registry.register(user, "s2");
        assertThat(registry.unregister(user, "s1")).isFalse();
        assertThat(registry.unregister(user, "s2")).isTrue();
        assertThat(registry.liveSessionCount(user)).isZero();
    }

    @Test
    void reconnectAfterEmptyIsFirstAgain() {
        registry.register(user, "s1");
        registry.unregister(user, "s1");
        assertThat(registry.register(user, "s2")).isTrue();
    }

    @Test
    void unknownUserOrSessionIsSafe() {
        assertThat(registry.unregister(UUID.randomUUID(), "x")).isFalse();
        assertThat(registry.register(null, "x")).isFalse();
        assertThat(registry.unregister(user, null)).isFalse();
    }

    @Test
    void usersAreIsolated() {
        UUID other = UUID.randomUUID();
        registry.register(user, "s1");
        assertThat(registry.register(other, "s1")).isTrue();
        assertThat(registry.unregister(user, "s1")).isTrue();
        assertThat(registry.liveSessionCount(other)).isEqualTo(1);
    }
}
