package com.soothingtech.glean.account;

import com.soothingtech.glean.task.TestSuiteIsolation;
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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 自动入程档位（P3）：
 * 1) 默认 BALANCED，支持 GET/PUT /api/v1/consent/auto-schedule；
 * 2) PUT /api/v1/consent 未传 autoScheduleMode 时保留原档位（防覆盖）；
 * 3) CONSERVATIVE 模式下高置信带时间消息拦入 PENDING_CONFIRM 而非自动入程。
 */
@SpringBootTest
@ActiveProfiles("test")
class AutoScheduleConsentIntegrationTest {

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
    void autoScheduleSurvivesConsentUpdateWithoutModeKey() throws Exception {
        Session s = newSession();

        // 默认 BALANCED
        MvcResult initRes = mockMvc.perform(get("/api/v1/consent/auto-schedule")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(initRes.getResponse().getContentAsString())
                .path("data").path("mode").asString()).isEqualTo("BALANCED");

        // 切换为 CONSERVATIVE
        MvcResult putRes = mockMvc.perform(put("/api/v1/consent/auto-schedule")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"CONSERVATIVE\"}"))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(putRes.getResponse().getContentAsString())
                .path("data").path("mode").asString()).isEqualTo("CONSERVATIVE");

        // 在权限控制页只提交 notifyApps/qqGroups/quietHours（不带 autoScheduleMode）
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L2\",\"scope\":{\"qqGroups\":[\"123456\"]}}"))
                .andExpect(status().isOk());

        // 自动入程档位必须保留为 CONSERVATIVE，不被清空
        MvcResult afterRes = mockMvc.perform(get("/api/v1/consent/auto-schedule")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(objectMapper.readTree(afterRes.getResponse().getContentAsString())
                .path("data").path("mode").asString()).isEqualTo("CONSERVATIVE");
    }

    @Test
    void conservativeModeInterceptsHighConfidenceTimedTask() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent/auto-schedule")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"mode\":\"CONSERVATIVE\"}"))
                .andExpect(status().isOk());

        UUID fragmentId = UUID.randomUUID();
        String text = "明天下午三点前把快递取了";
        String fingerprint = "fp:v1:" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, s.userId(), text, fingerprint);

        assertThat(skeletonService.createSkeleton(
                s.userId(), fragmentId, "MANUAL", text, fingerprint, OffsetDateTime.now())).isTrue();

        Map<String, Object> row = jdbcTemplate.queryForMap(
                "SELECT status, evidence::text AS ev FROM task WHERE source_message_id = ?", fragmentId);
        assertThat(row.get("status")).isEqualTo(TaskStatus.PENDING_CONFIRM.name());
        JsonNode ev = objectMapper.readTree(String.valueOf(row.get("ev")));
        assertThat(ev.path("triageReasons").toString()).contains("MODE_MANUAL");
    }

    private Session newSession() throws Exception {
        String phone = "135" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-auto-mode\",\"platform\":\"Web\"}"))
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
