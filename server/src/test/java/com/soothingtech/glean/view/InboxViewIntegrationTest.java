package com.soothingtech.glean.view;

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

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 收件箱投影（#50）：kind 取 card、只读、授权门禁、跨用户原文隔离。
 */
@SpringBootTest
@ActiveProfiles("test")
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
            assertThat(data.path("kind").asString()).isEqualTo("card");   // 冻结枚举：card = 收件箱
            assertThat(data.path("range").isNull()).isTrue();

            JsonNode items = data.path("items");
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
            assertThat(inbox(session.accessToken(), null).path("items").size()).isEqualTo(1);
            assertThat(inbox(session.accessToken(), "PENDING_CONFIRM").path("items").size()).isZero();

            jdbcTemplate.update("UPDATE task SET status = 'PENDING_CONFIRM' WHERE id = ?", taskId);

            assertThat(inbox(session.accessToken(), "PENDING_CONFIRM").path("items").size()).isEqualTo(1);
            assertThat(inbox(session.accessToken(), "CANDIDATE").path("items").size()).isZero();
        } finally {
            cleanup(taskId, fragmentId);
        }
    }

    @Test
    void crossUserSourceTextIsNotLeaked() throws Exception {
        Session owner = newSession();
        Session other = newSession();
        // 片段属于 other，任务属于 owner：投影时原文必须取不到（而不是返回别人的原文）
        UUID fragmentId = seedFragment(other.userId(), "别人的原文");
        UUID taskId = seedTask(owner.userId(), fragmentId, "任务属于我", "CANDIDATE");
        try {
            JsonNode items = inbox(owner.accessToken(), null).path("items");
            assertThat(items.size()).isEqualTo(1);
            assertThat(items.get(0).path("sourceText").isNull()).isTrue();
        } finally {
            cleanup(taskId, fragmentId);
        }
    }

    @Test
    void projectionDoesNotMutateTask() throws Exception {
        Session session = newSession();
        UUID fragmentId = seedFragment(session.userId(), "读侧不应改数据");
        UUID taskId = seedTask(session.userId(), fragmentId, "读侧不应改数据", "CANDIDATE");
        try {
            Map<String, Object> before = jdbcTemplate.queryForMap(
                    "SELECT status, version, updated_at FROM task WHERE id = ?", taskId);
            inbox(session.accessToken(), null);
            Map<String, Object> after = jdbcTemplate.queryForMap(
                    "SELECT status, version, updated_at FROM task WHERE id = ?", taskId);
            assertThat(after).isEqualTo(before);
        } finally {
            cleanup(taskId, fragmentId);
        }
    }

    @Test
    void inboxExposesEnrichedFieldsAndPatchSupportsInlineQuickFix() throws Exception {
        Session session = newSession();
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, conversation_id, sender_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'QQ', 'grp-1001', '软工2班班长', '今晚提交实验报告', ?, true, false, '{\"conversationName\":\"软工2班通知群\"}'::jsonb, now(), now())",
                fragmentId, session.userId(), "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = seedTask(session.userId(), fragmentId, "提交实验报告", "PENDING_CONFIRM");
        try {
            // 1. 初始投影透出发件人、来源渠道、中文类型标签与推导的拦截原因
            JsonNode item = inbox(session.accessToken(), null).path("items").get(0);
            assertThat(item.path("typeLabel").asString()).isEqualTo("取件");
            assertThat(item.path("sender").asString()).isEqualTo("软工2班班长");
            assertThat(item.path("source").path("sourceType").asString()).isEqualTo("QQ");
            assertThat(item.path("source").path("conversation").asString()).isEqualTo("软工2班通知群");
            assertThat(item.path("reasons").toString()).contains("TIME_MISSING");

            // 2. 内联补全：填写发件人身份、地点、备注、截止时间
            mockMvc.perform(patch("/api/v1/tasks/" + taskId)
                            .header("Authorization", "Bearer " + session.accessToken())
                            .header("If-Match", "0")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"senderLabel\":\"助教\",\"placeText\":\"教三-201\",\"note\":\"带学生证\","
                                    + "\"deadline\":\"2026-12-20T23:59:00+08:00\"}"))
                    .andExpect(status().isOk());

            JsonNode updated = inbox(session.accessToken(), null).path("items").get(0);
            assertThat(updated.path("senderLabel").asString()).isEqualTo("助教");
            assertThat(updated.path("placeText").asString()).isEqualTo("教三-201");
            assertThat(updated.path("note").asString()).isEqualTo("带学生证");
            assertThat(updated.path("deadline").asString()).contains("2026-12-20");

            // 3. 形态切换（截止任务 -> 日程）：通过 clear 清空 deadline 并写入 windowStart/windowEnd
            int ver = updated.path("version").asInt();
            mockMvc.perform(patch("/api/v1/tasks/" + taskId)
                            .header("Authorization", "Bearer " + session.accessToken())
                            .header("If-Match", String.valueOf(ver))
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"windowStart\":\"2026-12-20T14:00:00+08:00\","
                                    + "\"windowEnd\":\"2026-12-20T15:00:00+08:00\","
                                    + "\"clear\":[\"deadline\",\"note\"]}"))
                    .andExpect(status().isOk());

            JsonNode switched = inbox(session.accessToken(), null).path("items").get(0);
            assertThat(switched.path("deadline").isNull()).isTrue();
            assertThat(switched.path("note").isNull()).isTrue();
            assertThat(switched.path("windowStart").asString()).contains("2026-12-20");
            assertThat(switched.path("windowEnd").asString()).contains("2026-12-20");
        } finally {
            jdbcTemplate.update("DELETE FROM task_revision WHERE task_id = ?", taskId);
            cleanup(taskId, fragmentId);
        }
    }

    @Test
    void inboxRequiresL1Consent() throws Exception {
        Session session = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + session.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\"}"))
                .andExpect(status().isOk());

        MvcResult res = mockMvc.perform(get("/api/v1/views/inbox")
                        .header("Authorization", "Bearer " + session.accessToken()))
                .andReturn();
        assertThat(res.getResponse().getStatus()).isEqualTo(403);
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString()).path("code").asString())
                .isEqualTo("E5005");
    }

    private JsonNode inbox(String token, String status) throws Exception {
        String url = status == null ? "/api/v1/views/inbox" : "/api/v1/views/inbox?status=" + status;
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
