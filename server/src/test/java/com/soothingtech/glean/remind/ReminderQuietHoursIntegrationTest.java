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

/** #48：免打扰时段（几乎全天）下，到点提醒只记 SUPPRESSED，不发通知。 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "glean.remind.suppress.quiet-start=00:00",
        "glean.remind.suppress.quiet-end=23:59"
})
class ReminderQuietHoursIntegrationTest {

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
    void dueReminderInQuietHoursIsSuppressed() throws Exception {
        UUID userId = newUserId();
        UUID taskId = seedTask(userId);
        UUID reminderId = UUID.randomUUID();
        OffsetDateTime due = OffsetDateTime.now().minusMinutes(1);
        jdbcTemplate.update(
                "INSERT INTO reminder (id, user_id, plan_id, task_id, trigger_at, channel, state, created_at) "
                        + "VALUES (?, ?, NULL, ?, ?, 'POLL', 'ARMED', now())",
                reminderId, userId, taskId, due);
        redis.opsForZSet().add(ReminderService.ZSET_KEY, reminderId.toString(),
                (double) due.toInstant().toEpochMilli());

        reminderService.pollDue();

        assertThat(jdbcTemplate.queryForObject(
                "SELECT state FROM reminder WHERE id = ?", String.class, reminderId)).isEqualTo("SENT");
        assertThat(jdbcTemplate.queryForObject(
                "SELECT result FROM reminder WHERE id = ?", String.class, reminderId)).isEqualTo("SUPPRESSED");
        cleanup(taskId, reminderId);
    }

    private UUID newUserId() throws Exception {
        String phone = "131" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-q\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        return UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
    }

    private UUID seedTask(UUID userId) {
        UUID fragmentId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', '免打扰用例', ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, "fp:v1:" + UUID.randomUUID().toString().replace("-", ""));
        UUID taskId = UUID.randomUUID();
        jdbcTemplate.update(
                "INSERT INTO task (id, user_id, source_message_id, title, type, confidence, status, evidence, version, created_at, updated_at) "
                        + "VALUES (?, ?, ?, '免打扰用例', '取件', 0.90, 'CONFIRMED', '{}'::jsonb, 0, now(), now())",
                taskId, userId, fragmentId);
        return taskId;
    }

    private void cleanup(UUID taskId, UUID reminderId) {
        redis.opsForZSet().remove(ReminderService.ZSET_KEY, reminderId.toString());
        jdbcTemplate.update("DELETE FROM reminder WHERE task_id = ?", taskId);
        jdbcTemplate.update("DELETE FROM task WHERE id = ?", taskId);
    }
}