package com.soothingtech.glean.remind;

import com.soothingtech.glean.remind.app.ReminderService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #48 抑制规则：免打扰关闭时，验证「每日上限」「同任务去重」与正常投递。
 * （免打扰本身由 {@link ReminderQuietHoursIntegrationTest} 覆盖）
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "glean.remind.suppress.quiet-start=00:00",
        "glean.remind.suppress.quiet-end=00:00",
        "glean.remind.suppress.max-per-task-per-day=2",
        "glean.remind.suppress.dedupe-minutes=60"
})
class ReminderSuppressRulesIntegrationTest {

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        com.soothingtech.glean.task.TestSuiteIsolation.register(registry);
    }

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private ReminderService reminderService;

    @Autowired
    private StringRedisTemplate redis;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void overDailyCapIsSuppressed() throws Exception {
        Scaffold sc = scaffold();
        seedDelivered(sc.taskId(), OffsetDateTime.now().minusMinutes(120));
        seedDelivered(sc.taskId(), OffsetDateTime.now().minusMinutes(90));

        UUID dueId = seedDue(sc.taskId());
        reminderService.pollDue();

        assertThat(resultOf(dueId)).isEqualTo("SUPPRESSED");
        cleanup(sc.taskId(), dueId);
    }

    @Test
    void duplicateWithinWindowIsSuppressed() throws Exception {
        Scaffold sc = scaffold();
        seedDelivered(sc.taskId(), OffsetDateTime.now().minusMinutes(10));

        UUID dueId = seedDue(sc.taskId());
        reminderService.pollDue();

        assertThat(resultOf(dueId)).isEqualTo("SUPPRESSED");
        cleanup(sc.taskId(), dueId);
    }

    @Test
    void withoutHistoryIsDelivered() throws Exception {
        Scaffold sc = scaffold();
        UUID dueId = seedDue(sc.taskId());
        reminderService.pollDue();

        assertThat(resultOf(dueId)).isEqualTo("DELIVERED");
        cleanup(sc.taskId(), dueId);
    }

    private String resultOf(UUID reminderId) {
        return jdbcTemplate.queryForObject("SELECT result FROM reminder WHERE id = ?", String.class, reminderId);
    }

    private UUID seedDelivered(UUID taskId, OffsetDateTime triggerAt) {
        UUID id = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, result, created_at) "
                        + "SELECT ?, user_id, NULL, id, ?, 'POLL', 'SENT', 'DELIVERED', now() FROM task WHERE id = ?",
                id, triggerAt, taskId);
        return id;
    }

    private UUID seedDue(UUID taskId) {
        UUID id = UUID.randomUUID();
        OffsetDateTime due = OffsetDateTime.now().minusMinutes(1);
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, created_at) "
                        + "SELECT ?, user_id, NULL, id, ?, 'POLL', 'ARMED', now() FROM task WHERE id = ?",
                id, due, taskId);
        redis.opsForZSet().add(ReminderService.ZSET_KEY, id.toString(),
                (double) due.toInstant().toEpochMilli());
        return id;
    }

    private Scaffold scaffold() throws Exception {
        String phone = "132" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-s\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());

        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', '抑制规则用例', ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '抑制规则用例', '取件', 0.90, 'CONFIRMED', '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId);
        return new Scaffold(taskId);
    }

    private void cleanup(UUID taskId, UUID dueId) {
        redis.opsForZSet().remove(ReminderService.ZSET_KEY, dueId.toString());
        jdbcTemplate.update("DELETE FROM reminder WHERE task_id = ?", taskId);
        jdbcTemplate.update("DELETE FROM task WHERE id = ?", taskId);
    }

    private record Scaffold(UUID taskId) {
    }
}