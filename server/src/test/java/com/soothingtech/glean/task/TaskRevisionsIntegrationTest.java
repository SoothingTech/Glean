package com.soothingtech.glean.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 修订历史接口（F09 溯源）：按版本倒序返回，限流生效，越权返回 404。
 */
@SpringBootTest
@ActiveProfiles("test")
class TaskRevisionsIntegrationTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        TestSuiteIsolation.register(registry);
    }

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
    void revisionsAreReturnedNewestFirst() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "修订用例");
        seedRevision(taskId, 0, "CREATED", "{\"title\":\"修订用例\"}");
        seedRevision(taskId, 1, "CONFIRMED", "{\"status\":\"CONFIRMED\"}");
        seedRevision(taskId, 2, "DONE", "{\"status\":\"DONE\"}");

        MvcResult res = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
        assertThat(data.size()).isEqualTo(3);
        assertThat(data.get(0).path("version").asInt()).isEqualTo(2);
        assertThat(data.get(0).path("action").asString()).isEqualTo("DONE");
        assertThat(data.get(2).path("version").asInt()).isZero();

        // limit 生效
        MvcResult limited = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .param("limit", "1")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(limited.getResponse().getContentAsString())
                .path("data").size()).isEqualTo(1);
    }

    /** 白名单：before/after 里将来可能出现的敏感键（如 evidence/原文）不能透出 */
    @Test
    void revisionSnapshotsAreProjectedToWhitelist() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "白名单用例");
        jdbcTemplate.update(
                "INSERT INTO task_revision (id, task_id, version, action, before, after, actor, created_at) "
                        + "VALUES (?, ?, 0, 'UPDATED', ?::jsonb, ?::jsonb, 'dev-test', now())",
                UUID.randomUUID(), taskId,
                "{\"status\":\"CANDIDATE\",\"sourceText\":\"不应外泄的原文\"}",
                "{\"status\":\"CONFIRMED\",\"evidence\":{\"title\":\"敏感\"}}");

        MvcResult res = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        String body = res.getResponse().getContentAsString();
        assertThat(body).contains("CONFIRMED");
        assertThat(body).doesNotContain("不应外泄的原文");
        assertThat(body).doesNotContain("evidence");
    }

    /** 参数类型错误要回 {code,message} 信封，而不是 400 空 body */
    @Test
    void invalidLimitReturnsEnvelope() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "参数校验");
        MvcResult res = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .param("limit", "abc")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isBadRequest())
                .andReturn();
        String body = res.getResponse().getContentAsString();
        assertThat(body).isNotEmpty();
        assertThat(objectMapper.readTree(body).path("code").asString()).isEqualTo("E9001");
    }

    /** 游标翻页：before 只返回更早的版本，可逐页看完历史 */
    @Test
    void beforeCursorPagesThroughHistory() throws Exception {
        Session s = newSession();
        UUID taskId = seedTask(s.userId(), "翻页用例");
        for (int v = 0; v < 5; v++) {
            seedRevision(taskId, v, "UPDATED", "{\"status\":\"CONFIRMED\"}");
        }

        MvcResult page1 = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .param("limit", "2")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var items1 = objectMapper.readTree(page1.getResponse().getContentAsString()).path("data");
        assertThat(items1.size()).isEqualTo(2);
        assertThat(items1.get(0).path("version").asInt()).isEqualTo(4);
        assertThat(items1.get(1).path("version").asInt()).isEqualTo(3);

        // 用最后一条的版本号继续往前翻
        MvcResult page2 = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .param("limit", "2")
                        .param("before", "3")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var items2 = objectMapper.readTree(page2.getResponse().getContentAsString()).path("data");
        assertThat(items2.size()).isEqualTo(2);
        assertThat(items2.get(0).path("version").asInt()).isEqualTo(2);
        assertThat(items2.get(1).path("version").asInt()).isEqualTo(1);

        MvcResult page3 = mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .param("limit", "2")
                        .param("before", "1")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var items3 = objectMapper.readTree(page3.getResponse().getContentAsString()).path("data");
        assertThat(items3.size()).isEqualTo(1);
        assertThat(items3.get(0).path("version").asInt()).isZero();
    }

    @Test
    void otherUsersTaskReturnsNotFound() throws Exception {
        Session owner = newSession();
        Session stranger = newSession();
        UUID taskId = seedTask(owner.userId(), "别人的任务");

        mockMvc.perform(get("/api/v1/tasks/" + taskId + "/revisions")
                        .header("Authorization", "Bearer " + stranger.accessToken()))
                .andExpect(status().isNotFound());
    }

    private void seedRevision(UUID taskId, int version, String action, String afterJson) {
        jdbcTemplate.update(
                "INSERT INTO task_revision (id, task_id, version, action, before, after, actor, created_at) "
                        + "VALUES (?, ?, ?, ?, '{}'::jsonb, ?::jsonb, 'dev-test', now())",
                UUID.randomUUID(), taskId, version, action, afterJson);
    }

    private UUID seedTask(UUID userId, String title) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', 0.90, 'CONFIRMED', '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title);
        return taskId;
    }

    private Session newSession() throws Exception {
        String phone = "135" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-rev\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new Session(token, userId);
    }

    private record Session(String accessToken, UUID userId) {
    }
}