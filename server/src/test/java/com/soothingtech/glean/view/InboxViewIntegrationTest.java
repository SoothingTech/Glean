package com.soothingtech.glean.view;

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
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 收件箱投影（#50）：投影只读、字段正确、能带出来源原文、支持按状态筛选。
 *
 * <p>直接向库里写入片段与任务，避免依赖异步事件链路，把断言聚焦在投影本身。
 */
@SpringBootTest
class InboxViewIntegrationTest {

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
    void inboxProjectsTaskWithSourceText() throws Exception {
        Session session = newSession();
        String text = "明天下午三点前把快递取了";
        UUID fragmentId = seedFragment(session.userId(), text);
        UUID taskId = seedTask(session.userId(), fragmentId, text, "CANDIDATE");
        try {
            JsonNode data = inbox(session.accessToken(), null);
            assertThat(data.path("kind").asString()).isEqualTo("inbox");

            JsonNode items = data.path("items");
            assertThat(items.isArray()).isTrue();
            assertThat(items.size()).isEqualTo(1);

            JsonNode item = items.get(0);
            assertThat(item.path("taskId").asString()).isEqualTo(taskId.toString());
            assertThat(item.path("title").asString()).isEqualTo(text);
            assertThat(item.path("status").asString()).isEqualTo("CANDIDATE");
            assertThat(item.path("sourceText").asString()).isEqualTo(text);
        } finally {
            cleanup(taskId, fragmentId);
        }
    }

    @Test
    void inboxFiltersByStatus() throws Exception {
        Session session = newSession();
        UUID fragmentId = seedFragment(session.userId(), "周五前把书还了");
        UUID taskId = seedTask(session.userId(), fragmentId, "周五前把书还了", "CANDIDATE");
        try {
            // 默认收件箱含候选与待确认两档
            assertThat(inbox(session.accessToken(), null).path("items").size()).isEqualTo(1);
            // 只筛待确认：候选任务不应出现
            assertThat(inbox(session.accessToken(), "PENDING_CONFIRM").path("items").size()).isZero();

            jdbcTemplate.update("UPDATE task SET status = 'PENDING_CONFIRM' WHERE id = ?", taskId);

            assertThat(inbox(session.accessToken(), "PENDING_CONFIRM").path("items").size()).isEqualTo(1);
            // 待确认不再属于候选档
            assertThat(inbox(session.accessToken(), "CANDIDATE").path("items").size()).isZero();
        } finally {
            cleanup(taskId, fragmentId);
        }
    }

    private JsonNode inbox(String token, String status) throws Exception {
        String url = status == null
                ? "/api/v1/views/inbox"
                : "/api/v1/views/inbox?status=" + status;
        MvcResult res = mockMvc.perform(get(url).header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private UUID seedFragment(UUID userId, String text) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                id, userId, text, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        return id;
    }

    private UUID seedTask(UUID userId, UUID fragmentId, String title, String status) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', 0.00, ?, '{}'::jsonb, 0, now(), now())",
                id, userId, fragmentId, title, status);
        return id;
    }

    private void cleanup(UUID taskId, UUID fragmentId) {
        jdbcTemplate.update("DELETE FROM task WHERE id = ?", taskId);
        jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", fragmentId);
    }

    private Session newSession() throws Exception {
        String phone = "133" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-view\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new Session(token, userId);
    }

    private record Session(String accessToken, UUID userId) {
    }
}
