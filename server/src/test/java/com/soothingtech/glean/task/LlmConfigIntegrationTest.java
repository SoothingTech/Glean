package com.soothingtech.glean.task;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.util.FileSystemUtils;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 大模型管理接口：本机配置读写、Key 掩码、清除回退。
 *
 * <p>测试 profile 默认关闭本机配置，这里显式打开并指向 target 下的隔离目录。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "glean.task.extract.local-config-enabled=true",
        "glean.task.extract.config-dir=target/test-llm-config"
})
class LlmConfigIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    private MockMvc mockMvc;

    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @AfterEach
    void cleanUp() throws Exception {
        FileSystemUtils.deleteRecursively(Path.of("target/test-llm-config"));
    }

    @Test
    void savesConfigLocallyAndNeverReturnsPlaintextKey() throws Exception {
        Session session = login();
        String auth = "Bearer " + session.token();

        mockMvc.perform(get("/api/v1/llm/config").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("NONE"))
                .andExpect(jsonPath("$.data.hasApiKey").value(false));

        String body = """
                {
                  "enabled": true,
                  "provider": "deepseek",
                  "baseUrl": "https://api.deepseek.com/v1",
                  "model": "deepseek-chat",
                  "apiKey": "sk-test-secret-9876",
                  "temperature": 0.0,
                  "maxOutputTokens": 600,
                  "jsonMode": true
                }
                """;

        MvcResult saved = mockMvc.perform(put("/api/v1/llm/config")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("LOCAL"))
                .andExpect(jsonPath("$.data.model").value("deepseek-chat"))
                .andExpect(jsonPath("$.data.hasApiKey").value(true))
                .andExpect(jsonPath("$.data.apiKeyHint").value("****9876"))
                .andReturn();

        assertThat(saved.getResponse().getContentAsString()).doesNotContain("sk-test-secret-9876");

        mockMvc.perform(get("/api/v1/llm/config").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("LOCAL"))
                .andExpect(jsonPath("$.data.apiKeyHint").value("****9876"));

        mockMvc.perform(delete("/api/v1/llm/config").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.source").value("NONE"))
                .andExpect(jsonPath("$.data.hasApiKey").value(false));
    }

    private Session login() throws Exception {
        String phone = "139" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-llm\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        return new Session(token);
    }

    private record Session(String token) {
    }
}
