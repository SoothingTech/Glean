package com.soothingtech.glean.ingest;

import com.soothingtech.glean.ingest.app.IngestApplicationService;
import com.soothingtech.glean.ingest.domain.SourceType;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 来源状态的四个展示态与门禁语义（#36）：
 * UNAUTHORIZED / DISABLED / CONNECTED / READY，门禁只看 enabled。
 */
@SpringBootTest
@ActiveProfiles("test")
@org.springframework.test.context.TestPropertySource(
        properties = "glean.ingest.bot.reset-connections-on-startup=false")
class QqOnlineStateIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private IngestApplicationService ingestService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void manualDisableBlocksCallbackAndReEnableRestores() throws Exception {
        Session s = newSession();
        try {
            grantL2(s.accessToken());
            assertStatus(s.accessToken(), "READY");           // 已授权、尚未连接
            assertCallbackCode(s.accessToken(), "qq-1", "0");
            assertStatus(s.accessToken(), "CONNECTED");       // 收到消息即证明连接

            putEnabled(s.accessToken(), false);
            assertStatus(s.accessToken(), "DISABLED");
            assertCallbackCode(s.accessToken(), "qq-2", "E1004");

            putEnabled(s.accessToken(), true);
            // 停用不清除连接事实：刚才那条消息仍在 90 秒窗口内
            assertStatus(s.accessToken(), "CONNECTED");
            assertCallbackCode(s.accessToken(), "qq-3", "0");
        } finally {
            cleanup(s.userId());
        }
    }

    @Test
    void consentChangeDoesNotOverrideManualDisable() throws Exception {
        Session s = newSession();
        try {
            grantL2(s.accessToken());
            putEnabled(s.accessToken(), false);
            assertStatus(s.accessToken(), "DISABLED");

            // 用户升级 L3：不应把人工停用的 QQ 重新启用
            mockMvc.perform(put("/api/v1/consent")
                            .header("Authorization", "Bearer " + s.accessToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"level\":\"L3\"}"))
                    .andExpect(status().isOk());

            assertStatus(s.accessToken(), "DISABLED");
            assertCallbackCode(s.accessToken(), "qq-consent", "E1004");
        } finally {
            cleanup(s.userId());
        }
    }

    @Test
    void connectionStateIsSeparateFromEnabled() throws Exception {
        Session s = newSession();
        try {
            grantL2(s.accessToken());
            ingestService.markSourceConnected(s.userId(), SourceType.QQ);
            assertStatus(s.accessToken(), "CONNECTED");

            // 模拟进程重启/连接断开：只清该用户的连接标记，仍处于启用状态
            // （全局启动清理由开关控制，测试里关闭以免影响其它用例）
            ingestService.markSourceDisconnected(s.userId(), SourceType.QQ, "服务重启，等待重连");
            assertStatus(s.accessToken(), "READY");
            assertCallbackCode(s.accessToken(), "qq-restart", "0");
        } finally {
            cleanup(s.userId());
        }
    }

    @Test
    void authorizedSourceWithoutConnectionShowsReadyNotDisabled() throws Exception {
        Session s = newSession();
        try {
            // 微信没有连接通道：授权后应展示「已启用」，而不是被误判成离线/停用
            mockMvc.perform(put("/api/v1/consent")
                            .header("Authorization", "Bearer " + s.accessToken())
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"level\":\"L2\"}"))
                    .andExpect(status().isOk());
            assertThat(statusOf(s.accessToken(), "WECHAT")).isEqualTo("READY");
        } finally {
            cleanup(s.userId());
        }
    }

    private void cleanup(UUID userId) {
        jdbcTemplate.update("DELETE FROM ingest_retry WHERE user_id = ?", userId);
        jdbcTemplate.update("DELETE FROM ingest_source_state WHERE user_id = ?", userId);
    }

    private void grantL2(String token) throws Exception {
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L2\"}"))
                .andExpect(status().isOk());
    }

    private void putEnabled(String token, boolean enabled) throws Exception {
        mockMvc.perform(put("/api/v1/ingest/sources/QQ/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\":" + enabled + ",\"note\":\"test\"}"))
                .andExpect(status().isOk());
    }

    private void assertCallbackCode(String token, String messageId, String expectedCode) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"post_type\":\"message\",\"message_type\":\"group\","
                                + "\"message_id\":\"" + messageId + "\",\"group_id\":\"g-1\","
                                + "\"user_id\":\"u-1\",\"raw_message\":\"明天下午三点前取快递 " + messageId + "\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(body.path("code").asString()).isEqualTo(expectedCode);
    }

    private void assertStatus(String token, String expected) throws Exception {
        assertThat(statusOf(token, "QQ")).isEqualTo(expected);
    }

    private String statusOf(String token, String sourceId) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/ingest/sources")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode arr = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        for (JsonNode node : arr) {
            if (sourceId.equals(node.path("sourceId").asString())) {
                return node.path("status").asString();
            }
        }
        return "MISSING";
    }

    private Session newSession() throws Exception {
        String phone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-state\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String accessToken = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult meRes = mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(meRes.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new Session(accessToken, userId);
    }

    private record Session(String accessToken, UUID userId) {
    }
}
