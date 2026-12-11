package com.soothingtech.glean.view;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 客户端配置下发（5.9 / 5.7.3.7）：特性开关 + 上限 + 阈值 + 稳定版本号。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "glean.events.message-ingested-key=test:glean:events:message_ingested:clientcfg",
        "glean.task.consumer-enabled=false"
})
class ClientConfigIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private org.springframework.context.ApplicationContext context;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void requiresAuthentication() throws Exception {
        mockMvc.perform(get("/api/v1/config/client"))
                .andExpect(status().isUnauthorized());
    }

    @Test
    void returnsFeaturesAndLimits() throws Exception {
        Session s = newSession();
        MvcResult res = mockMvc.perform(get("/api/v1/config/client")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode data = objectMapper.readTree(res.getResponse().getContentAsString()).path("data");

        // 开关必须与容器里的 bean 一致（合入更多模块后自动变真，测试不写死分支状态）
        assertFlag(data, "batchTasks", "taskBatchService");
        assertFlag(data, "csvExport", "taskExportController");
        assertFlag(data, "icsExport", "planExportController");
        assertFlag(data, "syncChanges", "syncController");
        assertFlag(data, "calendarView", "calendarProjector");
        assertFlag(data, "llmExtraction", "extractionGateway");
        assertThat(data.path("features").path("calendarView").asBoolean()).isTrue();
        assertThat(data.path("limits").path("maxAttachmentMb").asInt()).isEqualTo(10);
        assertThat(data.path("limits").path("maxAudioMb").asInt()).isEqualTo(20);
        assertThat(data.path("limits").path("batchMaxItems").asInt()).isEqualTo(50);
        assertThat(data.path("thresholds").path("autoConfirm").asDouble()).isEqualTo(0.85);
        assertThat(data.path("thresholds").path("cardConfirm").asDouble()).isEqualTo(0.60);
        assertThat(data.path("remind").path("quietHours").asString()).isEqualTo("23:00-07:00");
        assertThat(data.path("version").asString()).hasSize(16);
    }

    private void assertFlag(JsonNode data, String flag, String beanName) {
        assertThat(data.path("features").path(flag).asBoolean())
                .as("feature %s 应与 bean %s 的存在性一致", flag, beanName)
                .isEqualTo(context.containsBean(beanName));
    }

    /**
     * 客户端配置**不查同意级别**：它只含能力开关与上限，不含用户数据。
     * L0（关闭）用户也要能拿到，否则连"关闭状态"都展示不出来。
     * 这是刻意的设计选择，用测试锁死，避免以后被"顺手加个门禁"。
     */
    @Test
    void configIsAvailableAtL0() throws Exception {
        Session s = newSession();
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L0\",\"scope\":{},\"clientRequestId\":\"" + UUID.randomUUID() + "\"}"))
                .andExpect(status().isOk());
        // 控制组：先证明 L0 真的生效，否则"能拿到配置"这条断言可能恒真（审查指出）
        mockMvc.perform(get("/api/v1/consent")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.level").value("L0"));
        mockMvc.perform(get("/api/v1/tasks")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));

        mockMvc.perform(get("/api/v1/config/client")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk());
    }

    @Test
    void versionIsStableAcrossCalls() throws Exception {
        Session s = newSession();
        String first = versionOf(s);
        String second = versionOf(s);
        assertThat(first).isEqualTo(second);
    }

    private String versionOf(Session s) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/config/client")
                        .header("Authorization", "Bearer " + s.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("version").asString();
    }

    private Session newSession() throws Exception {
        String phone = "136" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-config\",\"platform\":\"Web\"}"))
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