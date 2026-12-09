package com.soothingtech.glean.plan;

import com.soothingtech.glean.plan.event.TaskClosedConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.temporal.ChronoUnit;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * TaskClosed 订阅（5.4.2）：任务完成后立刻释放时段并注销提醒，而不是等下次重排。
 */
@SpringBootTest
class TaskClosedConsumerIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String STREAM = "test:glean:events:task_closed:" + UUID.randomUUID().toString().substring(0, 8);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("glean.plan.task-closed.stream-key", () -> STREAM);
        registry.add("glean.plan.task-closed.group-suffix", () -> UUID.randomUUID().toString().substring(0, 6));
    }

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private TaskClosedConsumer consumer;

    private MockMvc mockMvc;

    private final java.util.List<UUID> tasks = new java.util.ArrayList<>();
    private final java.util.List<UUID> fragments = new java.util.ArrayList<>();

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void closedTaskReleasesPlanAndCancelsReminder() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "TaskClosed 用例", day, day.plusHours(1));
        replan(s);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL", Integer.class, task)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, task)).isEqualTo(1);

        publishClosed(s.userId(), task, "DONE");
        consumer.pollStream();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, task)).isZero();
        cleanup();
    }

    /** 载荷缺 taskId/userId：不能崩，也不该留 pending */
    @Test
    void malformedPayloadDoesNotCrash() {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("eventType", "TaskClosed");
        payload.put("status", "DONE");
        redis.opsForStream().add(StreamRecords.mapBacked(payload).withStreamKey(STREAM));
        org.assertj.core.api.Assertions.assertThatCode(() -> consumer.pollStream())
                .doesNotThrowAnyException();
    }

    private void publishClosed(UUID userId, UUID taskId, String status) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("eventId", UUID.randomUUID().toString());
        payload.put("eventType", "TaskClosed");
        payload.put("taskId", taskId.toString());
        payload.put("userId", userId.toString());
        payload.put("status", status);
        payload.put("closedAt", OffsetDateTime.now().toString());
        redis.opsForStream().add(StreamRecords.mapBacked(payload).withStreamKey(STREAM));
    }

    private JsonNode replan(Session s) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/plans/replan")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private UUID seedTask(UUID userId, String title, OffsetDateTime start, OffsetDateTime end) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, title, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, window_start, window_end, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, ?, '取件', ?, ?, 0.90, 'CONFIRMED', '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId, title, start, end);
        tasks.add(taskId);
        fragments.add(fragmentId);
        return taskId;
    }

    private void cleanup() {
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM reminder WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM plan WHERE task_id = ?", id));
        tasks.forEach(id -> jdbcTemplate.update("DELETE FROM task WHERE id = ?", id));
        fragments.forEach(id -> jdbcTemplate.update("DELETE FROM message_fragment WHERE id = ?", id));
        tasks.clear();
        fragments.clear();
    }

    private Session newSession() throws Exception {
        String phone = "139" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-closed\",\"platform\":\"Web\"}"))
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