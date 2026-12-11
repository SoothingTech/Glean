package com.soothingtech.glean.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 批量操作（5.7.3.3 `POST /api/v1/tasks/batch`）：确认 / 忽略 / 改期，≤50 条，
 * 逐条独立事务、部分成功，带 Idempotency-Key 时回放首次响应。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "glean.events.task-closed-key=test:glean:events:task_closed:batch")
class TaskBatchIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private org.springframework.data.redis.core.StringRedisTemplate redis;

    private MockMvc mockMvc;

    private final List<UUID> tasks = new ArrayList<>();
    private final List<UUID> fragments = new ArrayList<>();

    @org.junit.jupiter.api.AfterEach
    void tearDown() {
        cleanup();   // 断言失败时用例末尾的 cleanup 不会执行
    }

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void confirmsAllGivenTasks() throws Exception {
        Session s = newSession();
        UUID a = seedTask(s.userId(), "批量确认 A");
        UUID b = seedTask(s.userId(), "批量确认 B");

        JsonNode data = postBatch(s, "CONFIRM", List.of(a, b), null);
        assertThat(data.path("successCount").asInt()).isEqualTo(2);
        assertThat(data.path("failedCount").asInt()).isZero();
        assertThat(statusOf(a)).isEqualTo("CONFIRMED");
        assertThat(statusOf(b)).isEqualTo("CONFIRMED");
        cleanup();
    }

    @Test
    void partialSuccessKeepsGoing() throws Exception {
        Session s = newSession();
        UUID ok = seedTask(s.userId(), "部分成功-有效");
        UUID missing = UUID.randomUUID();

        JsonNode data = postBatch(s, "CONFIRM", List.of(ok, missing), null);
        assertThat(data.path("successCount").asInt()).isEqualTo(1);
        assertThat(data.path("failedCount").asInt()).isEqualTo(1);
        JsonNode failed = null;
        for (JsonNode item : data.path("results")) {
            if (!item.path("ok").asBoolean()) {
                failed = item;
            }
        }
        assertThat(failed).isNotNull();
        assertThat(failed.path("code").asString()).isEqualTo("E2001");
        assertThat(statusOf(ok)).isEqualTo("CONFIRMED");
        cleanup();
    }

    @Test
    void rescheduleUpdatesWindow() throws Exception {
        Session s = newSession();
        UUID task = seedTask(s.userId(), "批量改期");
        OffsetDateTime start = OffsetDateTime.parse("2026-12-20T10:00:00+08:00");
        OffsetDateTime end = start.plusHours(2);

        JsonNode data = postBatch(s, "RESCHEDULE", List.of(task), start, end);
        assertThat(data.path("successCount").asInt()).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT window_start FROM task WHERE id = ?", OffsetDateTime.class, task).toInstant())
                .isEqualTo(start.toInstant());
        cleanup();
    }

    @Test
    void rejectsMoreThanFifty() throws Exception {
        Session s = newSession();
        List<UUID> ids = new ArrayList<>();
        for (int i = 0; i < 51; i++) {
            ids.add(UUID.randomUUID());
        }
        MvcResult res = mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("CONFIRM", ids, null, null)))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("code").asString()).isEqualTo("E9001");
    }

    @Test
    void rejectsUnknownAction() throws Exception {
        Session s = newSession();
        MvcResult res = mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("NOPE", List.of(UUID.randomUUID()), null, null)))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("code").asString()).isEqualTo("E9001");
    }

    @Test
    void idempotencyKeyReplaysFirstResponse() throws Exception {
        Session s = newSession();
        UUID task = seedTask(s.userId(), "幂等回放");
        String key = "batch-" + UUID.randomUUID();
        String payload = body("CONFIRM", List.of(task), null, null);

        String first = mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        // 把任务改成 CANCELLED：若缓存失效而真执行，CONFIRM 会因非法流转失败（E2006），
        // 这样断言才能真正判别"是回放还是又跑了一遍"
        jdbcTemplate.update("UPDATE task SET status = 'CANCELLED' WHERE id = ?", task);

        // 同一个 key + 同一请求：直接回放，不再重复执行
        String second = mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(payload))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString();

        assertThat(objectMapper.readTree(second).path("data").path("successCount").asInt()).isEqualTo(1);
        assertThat(objectMapper.readTree(first).path("data").path("successCount").asInt()).isEqualTo(1);
        assertThat(objectMapper.readTree(second).path("data").path("results").size()).isEqualTo(1);
        assertThat(objectMapper.readTree(second).path("data").path("action").asString()).isEqualTo("CONFIRM");
        // 回放不改数据库：任务仍是 CANCELLED
        assertThat(statusOf(task)).isEqualTo("CANCELLED");
        cleanup();
    }

    /** 同一个 key 换载荷属于误用：必须 409 E5004，不能静默回放旧结果 */
    @Test
    void sameKeyWithDifferentPayloadIsConflict() throws Exception {
        Session s = newSession();
        UUID a = seedTask(s.userId(), "幂等冲突 A");
        UUID b = seedTask(s.userId(), "幂等冲突 B");
        String key = "batch-" + UUID.randomUUID();
        postBatchWithKey(s, key, "CONFIRM", List.of(a));

        MvcResult res = mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("CONFIRM", List.of(b), null, null)))
                .andExpect(status().isConflict())
                .andReturn();
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("code").asString()).isEqualTo("E5004");
        cleanup();
    }

    /** 同一个幂等键正在处理中时，第二个请求应 409：缓存不是锁，不能让它双执行 */
    @Test
    void concurrentSameKeyIsRejectedWhileLocked() throws Exception {
        Session s = newSession();
        UUID task = seedTask(s.userId(), "并发锁");
        String key = "batch-lock-" + UUID.randomUUID();
        // 预置锁，模拟"另一个请求正在处理"
        redis.opsForValue().set("task:batch:lock:task:batch:idem:" + s.userId() + ":" + key,
                "1", java.time.Duration.ofSeconds(30));
        try {
            MvcResult res = mockMvc.perform(post("/api/v1/tasks/batch")
                            .header("Authorization", "Bearer " + s.accessToken())
                            .header("Idempotency-Key", key)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content(body("CONFIRM", List.of(task), null, null)))
                    .andExpect(status().isConflict())
                    .andReturn();
            assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                    .path("code").asString()).isEqualTo("E5004");
            assertThat(statusOf(task)).isEqualTo("CANDIDATE");   // 没被执行
        } finally {
            redis.delete("task:batch:lock:task:batch:idem:" + s.userId() + ":" + key);
            cleanup();
        }
    }

    /** 越权：批量操作别人的任务，逐条失败为 E2001，且任务状态不变 */
    @Test
    void batchOnOtherUsersTaskReportsNotFound() throws Exception {
        Session owner = newSession();
        UUID task = seedTask(owner.userId(), "别人的批量任务");

        Session stranger = newSession();
        JsonNode data = objectMapper.readTree(
                mockMvc.perform(post("/api/v1/tasks/batch")
                                .header("Authorization", "Bearer " + stranger.accessToken())
                                .contentType(MediaType.APPLICATION_JSON)
                                .content(body("CONFIRM", List.of(task), null, null)))
                        .andExpect(status().isOk())
                        .andReturn().getResponse().getContentAsString()).path("data");

        assertThat(data.path("successCount").asInt()).isZero();
        assertThat(data.path("failedCount").asInt()).isEqualTo(1);
        assertThat(data.path("results").get(0).path("code").asString()).isEqualTo("E2001");
        assertThat(statusOf(task)).isEqualTo("CANDIDATE");
        cleanup();
    }

    /** 越权：批量 CANCEL / RESCHEDULE 别人的任务也必须逐条 E2001 */
    @Test
    void otherUsersTaskCannotBeCancelledOrRescheduledInBatch() throws Exception {
        Session owner = newSession();
        UUID task = seedTask(owner.userId(), "别人的批量状态机");

        Session stranger = newSession();
        for (String action : new String[] {"CANCEL", "RESCHEDULE"}) {
            JsonNode data = objectMapper.readTree(
                    mockMvc.perform(post("/api/v1/tasks/batch")
                                    .header("Authorization", "Bearer " + stranger.accessToken())
                                    .contentType(MediaType.APPLICATION_JSON)
                                    .content(body(action, List.of(task),
                                            action.equals("RESCHEDULE") ? java.time.OffsetDateTime.now().plusDays(1) : null,
                                            action.equals("RESCHEDULE") ? java.time.OffsetDateTime.now().plusDays(1).plusHours(1) : null)))
                            .andExpect(status().isOk())
                            .andReturn().getResponse().getContentAsString()).path("data");
            assertThat(data.path("successCount").asInt()).as("action=%s", action).isZero();
            assertThat(data.path("results").get(0).path("code").asString())
                    .as("action=%s", action).isEqualTo("E2001");
        }
        assertThat(statusOf(task)).isEqualTo("CANDIDATE");
        cleanup();
    }

    /** L0 用户不能批量写（E5005）：批量是写操作，门禁与单条接口一致 */
    @Test
    void l0UserCannotBatch() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
        UUID task = seedTask(s.userId(), "L0 批量");
        mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body("CONFIRM", List.of(task), null, null)))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
        assertThat(statusOf(task)).isEqualTo("CANDIDATE");
        cleanup();
    }

    /** 批量取消：CANDIDATE 直接取消，状态落 CANCELLED */
    @Test
    void cancelActionWorks() throws Exception {
        Session s = newSession();
        UUID task = seedTask(s.userId(), "批量取消");
        JsonNode data = postBatch(s, "CANCEL", List.of(task), null);
        assertThat(data.path("successCount").asInt()).isEqualTo(1);
        assertThat(statusOf(task)).isEqualTo("CANCELLED");
        cleanup();
    }

    /** 重复 id 去重后只执行一次 */
    @Test
    void duplicateIdsAreDeduplicated() throws Exception {
        Session s = newSession();
        UUID task = seedTask(s.userId(), "重复 id");
        JsonNode data = postBatch(s, "CONFIRM", List.of(task, task, task), null);
        assertThat(data.path("successCount").asInt()).isEqualTo(1);
        assertThat(data.path("results").size()).isEqualTo(1);
        cleanup();
    }

    private JsonNode postBatchWithKey(Session s, String key, String action, List<UUID> ids) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .header("Idempotency-Key", key)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(action, ids, null, null)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private JsonNode postBatch(Session s, String action, List<UUID> ids,
                               OffsetDateTime start, OffsetDateTime end) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/tasks/batch")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body(action, ids, start, end)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private JsonNode postBatch(Session s, String action, List<UUID> ids, OffsetDateTime start) throws Exception {
        return postBatch(s, action, ids, start, start == null ? null : start.plusHours(2));
    }

    private String body(String action, List<UUID> ids, OffsetDateTime start, OffsetDateTime end) {
        var node = objectMapper.createObjectNode();
        node.put("action", action);
        var array = node.putArray("taskIds");
        ids.forEach(id -> array.add(id.toString()));
        if (start != null) {
            node.put("windowStart", start.toString());
        }
        if (end != null) {
            node.put("windowEnd", end.toString());
        }
        return node.toString();
    }

    private String statusOf(UUID taskId) {
        return jdbcTemplate.queryForObject("SELECT status FROM task WHERE id = ?", String.class, taskId);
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
                        + "VALUES (?, ?, ?, ?, '取件', 0.90, 'CANDIDATE', '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title);
        tasks.add(taskId);
        fragments.add(fragmentId);
        return taskId;
    }

    private void cleanup() {
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM task_revision WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM task WHERE id = ?", id));
        fragments.forEach(id -> jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", id));
        tasks.clear();
        fragments.clear();
    }

    private Session newSession() throws Exception {
        String phone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-batch\",\"platform\":\"Web\"}"))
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