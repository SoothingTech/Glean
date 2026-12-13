package com.soothingtech.glean.task;

import com.soothingtech.glean.task.ai.AiPreviewStore;
import com.soothingtech.glean.task.app.TaskSkeletonService;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.EvidenceSpan;
import com.soothingtech.glean.task.extract.ExtractionGateway;
import com.soothingtech.glean.task.extract.ExtractionRequest;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.TimePrecision;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 提交采集复用「AI处理」缓存：TaskSkeletonService 不再调用模型。
 */
@SpringBootTest
@ActiveProfiles("test")
@Import(PreviewReuseTest.GatewayConfig.class)
class PreviewReuseTest {

    @TestConfiguration
    static class GatewayConfig {
        @Bean
        @Primary
        ExtractionGateway previewTestGateway() {
            return mock(ExtractionGateway.class);
        }
    }

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private TaskSkeletonService skeletonService;

    @Autowired
    private AiPreviewStore previewStore;

    @Autowired
    private ExtractionGateway extractionGateway;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void submissionUsesPreviewWithoutCallingModelAgain() throws Exception {
        String phone = "132" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        UUID userId = login(phone);

        String text = "明天下午三点前把实验报告交到学习通";
        UUID fragmentId = UUID.randomUUID();
        String fingerprint = "fp:preview:" + UUID.randomUUID();
        String previewId = previewStore.save(userId, text, draft(), true, "extract/v1@test");
        assertThat(previewId).isNotBlank();

        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, ?::jsonb, now(), now())",
                fragmentId, userId, text, fingerprint,
                objectMapper.writeValueAsString(Map.of(
                        "aiPreviewId", previewId,
                        "aiPreviewOverride", Map.of(
                                "title", "用户修改后的实验任务",
                                "type", "PICKUP",
                                "place", "南门驿站",
                                "timePrecision", "MINUTE",
                                "deadline", "2026-12-13T20:00:00+08:00"))));

        boolean created = skeletonService.createSkeleton(
                userId, fragmentId, "MANUAL", text, fingerprint, OffsetDateTime.now());
        assertThat(created).isTrue();

        Map<String, Object> task = jdbcTemplate.queryForMap(
                "SELECT title, type, place_text, evidence::text AS evidence FROM task WHERE source_message_id = ?",
                fragmentId);
        assertThat(task.get("title")).isEqualTo("用户修改后的实验任务");
        assertThat(task.get("type")).isEqualTo("取件");
        assertThat(task.get("place_text")).isEqualTo("南门驿站");
        JsonNode extractTrace = objectMapper.readTree(String.valueOf(task.get("evidence")))
                .path("extractTrace");
        assertThat(extractTrace.path("previewUsed").asBoolean()).isTrue();
        assertThat(extractTrace.path("overrideUsed").asBoolean()).isTrue();
        assertThat(extractTrace.path("modelUsed").asBoolean()).isTrue();

        verify(extractionGateway, never()).extract(any(ExtractionRequest.class));
    }

    private UUID login(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-preview\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
    }

    private static Draft draft() {
        PlaceMatch place = new PlaceMatch(null, null, List.of(), 0.8,
                Map.of("text", "学习通"), PlaceMatch.MatchKind.MISS);
        return new Draft(
                TaskType.APPOINTMENT,
                "提交实验报告",
                Map.of("title", new EvidenceSpan(0, 7, "明天下午三点前")),
                Map.of("c_type", 0.9, "c_title", 0.95, "c_time", 0.9, "c_place", 0.8),
                null,
                false,
                null,
                null,
                OffsetDateTime.now().plusDays(1),
                TimePrecision.MINUTE,
                null,
                null,
                place);
    }
}
