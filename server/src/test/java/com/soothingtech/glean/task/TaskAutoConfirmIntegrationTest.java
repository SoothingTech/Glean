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
import org.springframework.test.context.TestPropertySource;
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
 * 自动入库与撤销（#33 / #34）：关闭「必须有时间」后，高置信任务直接 CONFIRMED，
 * 且必须能一键撤销回 CANDIDATE（F08 的验收要求）。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "glean.task.triage.require-time-for-auto-confirm=false")
class TaskAutoConfirmIntegrationTest {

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
    void highConfidenceAutoConfirmsAndCanBeUndone() throws Exception {
        Session s = newSession();
        UUID fragmentId = UUID.randomUUID();
        // 带时间的高置信文本：验证自动入库后 CREATED 修订可回滚。
        // 「关闭时间要求」这个开关本身的语义由 TriagePolicyTest 覆盖（单测更直接）
        String text = "明天下午三点前把快递取了";
        String fingerprint = "fp:v1:" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, s.userId(), text, fingerprint);

        assertThat(skeletonService.createSkeleton(
                s.userId(), fragmentId, "MANUAL", text, fingerprint, OffsetDateTime.now())).isTrue();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT id, status, confidence FROM task WHERE source_message_id = ?", fragmentId);
        assertThat(((Number) row.get("confidence")).doubleValue()).isGreaterThanOrEqualTo(0.85);
        assertThat((String) row.get("status")).isEqualTo(TaskStatus.CONFIRMED.name());

        // 一键撤销的可回滚前提：CREATED 修订的 before 必须记录初始状态 CANDIDATE。
        // （/tasks/{id}/undo 端点属 #67，本分支不合入它，故这里直接校验修订内容；
        //   #67 合入后由集成分支的端到端用例覆盖「点撤销真的回到 CANDIDATE」）
        String beforeJson = jdbcTemplate.queryForObject(
                "SELECT before::text FROM task_revision WHERE task_id = ?", String.class, row.get("id"));
        assertThat(objectMapper.readTree(beforeJson).path("status").asString())
                .isEqualTo(TaskStatus.CANDIDATE.name());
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
                                + "\"deviceId\":\"dev-auto\",\"platform\":\"Web\"}"))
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