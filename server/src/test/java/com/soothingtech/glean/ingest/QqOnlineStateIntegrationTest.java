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
 * QQ 来源在线状态（#36 缺口）：心跳过期后应判为离线，回调入口返回 E1004。
 *
 * <p>不做时间等待：直接把 last_heartbeat_at 回拨到窗口之外，再读接口与回调。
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
    void heartbeatTimeoutMarksBotOfflineAndRejectsCallback() throws Exception {
        String phone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        Session session = login(phone);
        String token = session.accessToken();
        UUID userId = session.userId();

        // 1) 升到 L2：QQ 回调要求 L2
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L2\"}"))
                .andExpect(status().isOk());

        // 2) 没有来源状态时允许回调（视为首次接入）
        mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"post_type":"message","message_type":"group","message_id":"qq-online-1",
                                 "group_id":"g-1","user_id":"u-1","raw_message":"[CQ:at,qq=1] 明天下午三点前取快递"}
                                """))
                .andExpect(status().isOk());

        // 3) 手动置在线，然后把心跳回拨到窗口之外
        mockMvc.perform(put("/api/v1/ingest/sources/QQ/status")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"online\":true,\"note\":\"test\"}"))
                .andExpect(status().isOk());
        assertThat(qqStatus(token)).isEqualTo("ONLINE");

        jdbcTemplate.update(
                "UPDATE ingest_source_state SET last_heartbeat_at = now() - interval '10 minutes' "
                        + "WHERE user_id = ? AND source_id = 'QQ'", userId);

        // 4) 读接口应判为离线
        assertThat(qqStatus(token)).isEqualTo("OFFLINE");

        // 5) 机器人回调应返回 E1004（HTTP 200 + 业务错误码）
        MvcResult res = mockMvc.perform(post("/api/v1/ingest/bot/qq")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"post_type":"message","message_type":"group","message_id":"qq-online-2",
                                 "group_id":"g-1","user_id":"u-1","raw_message":"取快递"}
                                """))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        assertThat(body.path("code").asString()).isEqualTo("E1004");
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

        // 登录返回的是令牌对，userId 需另取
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
