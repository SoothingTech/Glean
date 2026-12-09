package com.soothingtech.glean.ingest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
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
 * QQ 来源在线状态（#36 缺口）：
 * <ul>
 *   <li>心跳过期 → GET /sources 判为离线（展示层），但库里 recorded 标志不变</li>
 *   <li>心跳过期不影响入站回调：一条已通过鉴权的消息本身就是存活证明，处理后会刷新心跳并自愈</li>
 *   <li>只有「显式离线」（人工置离线 / 适配器断开）才拦回调并返回 E1004</li>
 * </ul>
 *
 * <p>不做时间等待：直接把 last_heartbeat_at 回拨到窗口之外再观察。
 */
@SpringBootTest
class QqOnlineStateIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void expiredHeartbeatShowsOfflineButInboundMessageSelfHeals() throws Exception {
        String phone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        Session session = login(phone);
        try {
            grantL2(session.accessToken());
            // 首次回调：没有来源状态，允许通过
            assertCallbackCode(session.accessToken(), "qq-1", "0");

            // 置在线后把心跳回拨 10 分钟
            putOnline(session.accessToken(), true);
            assertThat(qqStatus(session.accessToken())).isEqualTo("ONLINE");
            jdbcTemplate.update(
                    "UPDATE ingest_source_state SET last_heartbeat_at = now() - interval '10 minutes' "
                            + "WHERE user_id = ? AND source_id = 'QQ'", session.userId());

            // 展示层：离线
            assertThat(qqStatus(session.accessToken())).isEqualTo("OFFLINE");

            // 关键：库里 recorded 标志没被改动，说明离线是「读时判定」
            Boolean recorded = jdbcTemplate.queryForObject(
                    "SELECT online FROM ingest_source_state WHERE user_id = ? AND source_id = 'QQ'",
                    Boolean.class, session.userId());
            assertThat(recorded).isTrue();

            // 过期心跳不得拦消息：入站即存活证明
            assertCallbackCode(session.accessToken(), "qq-2", "0");
            assertThat(qqStatus(session.accessToken())).isEqualTo("ONLINE");
        } finally {
            cleanup(session.userId());
        }
    }

    @Test
    void explicitlyOfflineBotRejectsCallback() throws Exception {
        String phone = "136" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        Session session = login(phone);
        try {
            grantL2(session.accessToken());
            assertCallbackCode(session.accessToken(), "qq-off-1", "0");

            putOnline(session.accessToken(), false);
            assertThat(qqStatus(session.accessToken())).isEqualTo("OFFLINE");
            assertCallbackCode(session.accessToken(), "qq-off-2", "E1004");
        } finally {
            cleanup(session.userId());
        }
    }

    private void cleanup(UUID userId) {
        jdbcTemplate.update("DELETE FROM ingest_retry WHERE user_id = ?", userId);
    }

    private void grantL2(String token) throws Exception {
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L2\"}"))
                .andExpect(status().isOk());
    }

    private void putOnline(String token, boolean online) throws Exception {
        mockMvc.perform(put("/api/v1/ingest/sources/QQ/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\":" + online + ",\"note\":\"test\"}"))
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

    private String qqStatus(String token) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/ingest/sources")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode arr = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        for (JsonNode node : arr) {
            if ("QQ".equals(node.path("sourceId").asString())) {
                return node.path("status").asString();
            }
        }
        return "MISSING";
    }

    private Session login(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-qq-online\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        String accessToken = data.path("accessToken").asString();

        MvcResult meRes = mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + accessToken))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode me = objectMapper.readTree(meRes.getResponse().getContentAsString()).path("data");
        return new Session(accessToken, UUID.fromString(me.path("userId").asString()));
    }

    private record Session(String accessToken, UUID userId) {
    }
}
