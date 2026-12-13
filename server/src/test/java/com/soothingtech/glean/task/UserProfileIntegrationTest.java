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
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.file.Path;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 用户信息库接口：LLM 启用后可保存、读取、清除，内容不进审计。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = {
        "glean.task.extract.enabled=true",
        "glean.task.extract.local-config-enabled=false",
        "glean.task.extract.base-url=http://127.0.0.1:59999/v1",
        "glean.task.extract.model=test-model",
        "glean.task.extract.api-key=test-key",
        "glean.task.profile.local-enabled=true",
        "glean.task.profile.dir=target/test-profile"
})
class UserProfileIntegrationTest {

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
        FileSystemUtils.deleteRecursively(Path.of("target/test-profile"));
    }

    @Test
    void savesReadsAndClearsProfileWithoutLeakingContentIntoAudit() throws Exception {
        Session session = login();
        String auth = "Bearer " + session.token();

        mockMvc.perform(get("/api/v1/profile").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.available").value(true))
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.entries.length()").value(0));

        String body = """
                {
                  "enabled": true,
                  "entries": [
                    {"id": "p1", "category": "PLACE", "content": "常用取件点：南门菜鸟驿站"},
                    {"id": "p2", "category": "SCHEDULE", "content": "周三下午有课"}
                  ]
                }
                """;
        MvcResult saved = mockMvc.perform(put("/api/v1/profile")
                        .header("Authorization", auth)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(true))
                .andExpect(jsonPath("$.data.entries.length()").value(2))
                .andReturn();

        assertThat(saved.getResponse().getContentAsString()).contains("南门菜鸟驿站");

        mockMvc.perform(get("/api/v1/profile").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.entries[0].content").value("常用取件点：南门菜鸟驿站"));

        MvcResult audit = mockMvc.perform(get("/api/v1/audit").header("Authorization", auth)
                        .param("limit", "20"))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode profileAudit = null;
        for (JsonNode item : objectMapper.readTree(audit.getResponse().getContentAsString())
                .path("data").path("items")) {
            if ("profile.update".equals(item.path("action").asString())) {
                profileAudit = item;
                break;
            }
        }
        assertThat(profileAudit).isNotNull();
        assertThat(profileAudit.path("payload").path("entryCount").asInt()).isEqualTo(2);
        assertThat(audit.getResponse().getContentAsString()).doesNotContain("南门菜鸟驿站");

        mockMvc.perform(delete("/api/v1/profile").header("Authorization", auth))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.enabled").value(false))
                .andExpect(jsonPath("$.data.entries.length()").value(0));
    }

    private Session login() throws Exception {
        String phone = "138" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-profile\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        return new Session(token);
    }

    private record Session(String token) {
    }
}
