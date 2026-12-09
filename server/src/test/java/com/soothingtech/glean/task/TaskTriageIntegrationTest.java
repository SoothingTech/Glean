package com.soothingtech.glean.task;

import com.soothingtech.glean.task.app.TaskSkeletonService;
import com.soothingtech.glean.task.domain.TaskStatus;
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

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 三档分流（#33）：高置信但**缺时间**→ 待确认；无法识别 → 静默候选。
 *
 * <p>默认 {@code require-time-for-auto-confirm=true}：没有时间的任务排不进日程，
 * 不应自动进 CONFIRMED。自动入库路径见 {@link TaskAutoConfirmIntegrationTest}。
 */
@SpringBootTest
@ActiveProfiles("test")
class TaskTriageIntegrationTest {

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

    @Autowired
    private TaskSkeletonService skeletonService;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void confidentAndTimedTextAutoConfirms() throws Exception {
        Session s = newSession();
        Map<String, Object> row = create("明天下午三点前把快递取了", s.userId());

        // #31 合入后时间分项参与加权：类型精确 + 标题完整 + 时间说得清 → ≥0.85 且有时时间
        assertThat(((Number) row.get("confidence")).doubleValue()).isGreaterThanOrEqualTo(0.85);
        assertThat((String) row.get("status")).isEqualTo(TaskStatus.CONFIRMED.name());
    }

    @Test
    void confidentButUntimedTextWaitsForConfirmation() throws Exception {
        Session s = newSession();
        Map<String, Object> row = create("把快递取了", s.userId());

        // 有类型但没时间 → 不该自动进日程（词典弱命中给 0.6，落在待确认档）
        assertThat(((Number) row.get("confidence")).doubleValue()).isBetween(0.60, 0.85);
        assertThat((String) row.get("status")).isEqualTo(TaskStatus.PENDING_CONFIRM.name());
    }

    @Test
    void unrecognizedTextLandsCandidate() throws Exception {
        Session s = newSession();
        Map<String, Object> row = create("今天天气不错", s.userId());

        // 「今天」会被解析成时间（c_time=0.8），但类型与标题都缺 → 总分仍低于 0.60
        assertThat(((Number) row.get("confidence")).doubleValue()).isLessThan(0.60);
        assertThat((String) row.get("status")).isEqualTo(TaskStatus.CANDIDATE.name());
    }

    private Map<String, Object> create(String text, UUID userId) {
        UUID fragmentId = UUID.randomUUID();
        String fingerprint = "fp:v1:" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, userId, text, fingerprint);
        boolean created = skeletonService.createSkeleton(
                userId, fragmentId, "MANUAL", text, fingerprint, OffsetDateTime.now());
        assertThat(created).isTrue();
        return jdbcTemplate.queryForMap(
                "SELECT status, confidence FROM task WHERE source_message_id = ?", fragmentId);
    }

    private Session newSession() throws Exception {
        String phone = "134" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-triage\",\"platform\":\"Web\"}"))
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
