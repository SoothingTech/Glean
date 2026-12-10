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
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 增量变更集（5.7.3.7 `/sync/changes`）：游标分页、按 (updatedAt, id) 倒序、非法游标 400。
 */
@SpringBootTest
@ActiveProfiles("test")
class SyncChangesIntegrationTest {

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
    void pagesByCursorAndStopsAtEnd() throws Exception {
        Session s = newSession();
        UUID first = seedTask(s.userId(), "最早的", "2026-12-01T10:00:00+08:00");
        UUID second = seedTask(s.userId(), "中间的", "2026-12-02T10:00:00+08:00");
        UUID third = seedTask(s.userId(), "最新的", "2026-12-03T10:00:00+08:00");

        // 第一页：2 条（最新在前），带 nextCursor
        MvcResult page1 = mockMvc.perform(get("/api/v1/sync/changes")
                        .param("limit", "2")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var data1 = objectMapper.readTree(page1.getResponse().getContentAsString()).path("data");
        assertThat(data1.path("items").size()).isEqualTo(2);
        assertThat(data1.path("items").get(0).path("id").asString()).isEqualTo(third.toString());
        assertThat(data1.path("items").get(1).path("id").asString()).isEqualTo(second.toString());
        String cursor = data1.path("nextCursor").asString();
        assertThat(cursor).contains("_");

        // 第二页：用游标继续，只剩最早的
        MvcResult page2 = mockMvc.perform(get("/api/v1/sync/changes")
                        .param("limit", "2")
                        .param("since", cursor)
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        var data2 = objectMapper.readTree(page2.getResponse().getContentAsString()).path("data");
        assertThat(data2.path("items").size()).isEqualTo(1);
        assertThat(data2.path("items").get(0).path("id").asString()).isEqualTo(first.toString());
        assertThat(data2.path("nextCursor").isNull() || data2.path("nextCursor").isMissingNode()).isTrue();
        assertThat(data2.path("serverTs").asString()).isNotEmpty();
    }

    /** L0 用户不能拉增量变更集：它含任务 id 与状态，属于用户数据 */
    @Test
    void l0UserCannotSync() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + java.util.UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/sync/changes")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
    }

    @Test
    void invalidCursorIsRejected() throws Exception {
        Session s = newSession();
        mockMvc.perform(get("/api/v1/sync/changes")
                        .param("since", "not-a-cursor")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isBadRequest());
    }

    private UUID seedTask(UUID userId, String title, String updatedAt) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', 0.90, 'CONFIRMED', '{}'::jsonb, 0, ?::timestamptz, ?::timestamptz)",
                taskId, userId, fragmentId, title, updatedAt, updatedAt);
        return taskId;
    }

    private Session newSession() throws Exception {
        String phone = "138" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-sync\",\"platform\":\"Web\"}"))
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
