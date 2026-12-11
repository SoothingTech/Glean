package com.soothingtech.glean.plan;

import com.soothingtech.glean.plan.event.TaskClosedConsumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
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
@ActiveProfiles("test")
class TaskClosedConsumerIntegrationTest {

    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final String STREAM = "test:glean:events:task_closed:" + UUID.randomUUID().toString().substring(0, 8);

    @DynamicPropertySource
    static void props(DynamicPropertyRegistry registry) {
        registry.add("glean.events.task-closed-key", () -> STREAM);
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
        // 不在此处删流/建组：各用例自己发布并显式处理，避免与后台 @Scheduled 抢消息导致不确定
    }

    @Test
    void closedTaskReleasesPlanAndCancelsReminder() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(1).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "TaskClosed 用例", day, day.plusHours(1));
        replan(s);

        // 自检：消费端用的流 key 必须与本用例发布的一致
        assertThat(consumer.streamKey()).isEqualTo(STREAM);

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ? AND superseded_by IS NULL", Integer.class, task)).isEqualTo(1);
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, task)).isEqualTo(1);

        jdbcTemplate.update("UPDATE task SET status = 'DONE' WHERE id = ?", task);
        publishClosed(s.userId(), task, "DONE");
        handleLatest();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task)).isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM reminder WHERE task_id = ? AND state = 'ARMED'", Integer.class, task)).isZero();
        cleanup();
    }

    /** 同一 eventId 重复投递只处理一次：第二次不应删掉此刻有效的方案 */
    @Test
    void duplicateEventIsIgnored() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(2).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "重复事件", day, day.plusHours(1));
        replan(s);

        jdbcTemplate.update("UPDATE task SET status = 'DONE' WHERE id = ?", task);
        String eventId = publishClosed(s.userId(), task, "DONE");
        handleLatest();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task)).isZero();

        // 人为插一条新方案，再用同一 eventId 重放：应被去重跳过
        jdbcTemplate.update(
                "INSERT INTO plan (id, user_id, task_id, start_at, end_at, reason, solver, version, created_at) "
                        + "VALUES (?, ?, ?, ?, ?, '重放保护', 'GREEDY', 0, now())",
                UUID.randomUUID(), s.userId(), task, day, day.plusHours(1));
        publishClosed(s.userId(), task, "DONE", eventId);
        handleLatest();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task)).isEqualTo(1);
        cleanup();
    }

    /** 晚到事件：任务已被撤销回 CONFIRMED 并重新排程，旧事件不能删掉新方案 */
    @Test
    void lateEventDoesNotDeleteActivePlan() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(3).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "晚到事件", day, day.plusHours(1));
        replan(s);

        // 任务回到 CONFIRMED（模拟 undo 后重新确认），但事件仍带着旧的 DONE
        jdbcTemplate.update("UPDATE task SET status = 'CONFIRMED' WHERE id = ?", task);
        publishClosed(s.userId(), task, "DONE");
        handleLatest();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task)).isEqualTo(1);
        cleanup();
    }

    /** 消费组被删掉（NOGROUP）后能自愈：重建组并继续消费，不会永久静默 */
    @Test
    void recreatesConsumerGroupAfterItDisappears() throws Exception {
        Session s = newSession();
        OffsetDateTime day = OffsetDateTime.now(ZONE).plusDays(4).truncatedTo(ChronoUnit.DAYS).plusHours(9);
        UUID task = seedTask(s.userId(), "组重建", day, day.plusHours(1));
        replan(s);
        jdbcTemplate.update("UPDATE task SET status = 'DONE' WHERE id = ?", task);

        // 清空流（连组一起消失），再发布：pollStream 必须自己把组建回来并从 0-0 排空
        redis.delete(STREAM);
        publishClosed(s.userId(), task, "DONE");
        consumer.pollStream();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM plan WHERE task_id = ?", Integer.class, task)).isZero();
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

    /** 从流里读最新一条并直接交给 handle：绕开消费组，避免与后台调度器竞争 */
    private void handleLatest() {
        var records = redis.opsForStream()
                .range(STREAM, org.springframework.data.domain.Range.unbounded());
        assertThat(records).isNotNull();
        assertThat(records).isNotEmpty();
        consumer.handle(records.get(records.size() - 1));
    }

    private String publishClosed(UUID userId, UUID taskId, String status) {
        return publishClosed(userId, taskId, status, UUID.randomUUID().toString());
    }

    private String publishClosed(UUID userId, UUID taskId, String status, String eventId) {
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("eventId", eventId);
        payload.put("eventType", "TaskClosed");
        payload.put("taskId", taskId.toString());
        payload.put("userId", userId.toString());
        payload.put("status", status);
        payload.put("closedAt", OffsetDateTime.now().toString());
        redis.opsForStream().add(StreamRecords.mapBacked(payload).withStreamKey(STREAM));
        return eventId;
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