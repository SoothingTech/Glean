package com.soothingtech.glean.task;

import com.soothingtech.glean.task.app.TaskSkeletonService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 抽取链路证据（#35）：即使没有接入真实模型，也要把「提示词版本 + 是否用到模型」写进任务证据，
 * 便于换提示词后做回归对比。
 *
 * <p>直接调用服务层（不经 Redis 事件链路），把断言聚焦在证据写入本身。
 */
@SpringBootTest
@ActiveProfiles("test")
class ExtractionTraceIntegrationTest {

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
    void taskEvidenceRecordsPromptVersionAndModelUsage() throws Exception {
        String phone = "135" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        Session session = login(phone);

        UUID fragmentId = UUID.randomUUID();
        String text = "明天下午三点前把快递取了";
        String fingerprint = "fp:v1:" + UUID.randomUUID().toString().replace("-", "");
        jdbcTemplate.update(
                "INSERT INTO message_fragment (id, user_id, source_id, text, fingerprint, prefiltered, truncated, metadata, captured_at, created_at) "
                        + "VALUES (?, ?, 'MANUAL', ?, ?, true, false, '{}'::jsonb, now(), now())",
                fragmentId, session.userId(), text, fingerprint);

        boolean created = skeletonService.createSkeleton(
                session.userId(), fragmentId, "MANUAL", text, fingerprint, OffsetDateTime.now());
        assertThat(created).isTrue();

        String evidenceJson = jdbcTemplate.queryForObject(
                "SELECT evidence::text FROM task WHERE source_message_id = ?", String.class, fragmentId);
        JsonNode trace = objectMapper.readTree(evidenceJson).path("extractTrace");

        assertThat(trace.isMissingNode()).isFalse();
        assertThat(trace.path("prompt").asString()).endsWith("-stub");   // 默认桩网关
        assertThat(trace.path("modelUsed").asBoolean()).isFalse();       // 未配置模型时不调用
        assertThat(trace.path("rule").asString()).isEqualTo("rule/v1");
    }

    private Session login(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-trace\",\"platform\":\"Web\"}"))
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
