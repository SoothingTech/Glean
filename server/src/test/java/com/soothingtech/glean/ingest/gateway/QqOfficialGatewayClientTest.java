package com.soothingtech.glean.ingest.gateway;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Gateway 帧构造与重连策略（纯单测，不连网络）。
 */
class QqOfficialGatewayClientTest {

    @Test
    @SuppressWarnings("unchecked")
    void identifyFrameFollowsOfficialFormat() {
        Map<String, Object> frame = QqOfficialGatewayClient.identifyFrame("token-123", 1 << 25);

        assertThat(frame.get("op")).isEqualTo(2);
        Map<String, Object> d = (Map<String, Object>) frame.get("d");
        assertThat(d.get("token")).isEqualTo("QQBot token-123");
        assertThat(d.get("intents")).isEqualTo(33554432);
        assertThat(d.get("shard")).isEqualTo(List.of(0, 1));
        assertThat(d).containsKey("properties");
    }

    @Test
    @SuppressWarnings("unchecked")
    void resumeFrameCarriesSessionAndSeq() {
        Map<String, Object> frame = QqOfficialGatewayClient.resumeFrame("tk", "session-1", 42L);

        assertThat(frame.get("op")).isEqualTo(6);
        Map<String, Object> d = (Map<String, Object>) frame.get("d");
        assertThat(d.get("token")).isEqualTo("QQBot tk");
        assertThat(d.get("session_id")).isEqualTo("session-1");
        assertThat(d.get("seq")).isEqualTo(42L);
    }

    @Test
    void heartbeatFrameCarriesLatestSeqOrNull() {
        assertThat(QqOfficialGatewayClient.heartbeatFrame(7L))
                .containsEntry("op", 1)
                .containsEntry("d", 7L);
        assertThat(QqOfficialGatewayClient.heartbeatFrame(null))
                .containsEntry("op", 1)
                .containsEntry("d", null);
    }

    @Test
    void backoffGrowsThenCapsAtThirtySeconds() {
        assertThat(QqOfficialGatewayClient.backoffSeconds(1)).isEqualTo(1);
        assertThat(QqOfficialGatewayClient.backoffSeconds(2)).isEqualTo(2);
        assertThat(QqOfficialGatewayClient.backoffSeconds(4)).isEqualTo(8);
        assertThat(QqOfficialGatewayClient.backoffSeconds(6)).isEqualTo(30);
        assertThat(QqOfficialGatewayClient.backoffSeconds(20)).isEqualTo(30);
        assertThat(QqOfficialGatewayClient.backoffSeconds(0)).isEqualTo(1);
    }

    @Test
    void onlyInvalidSessionCodesRequireFreshIdentify() {
        assertThat(QqOfficialGatewayClient.invalidatesSession(4006)).isTrue();
        assertThat(QqOfficialGatewayClient.invalidatesSession(4007)).isTrue();
        assertThat(QqOfficialGatewayClient.invalidatesSession(4009)).isTrue();
        assertThat(QqOfficialGatewayClient.invalidatesSession(1000)).isFalse();
        assertThat(QqOfficialGatewayClient.invalidatesSession(4914)).isFalse();
    }
}
