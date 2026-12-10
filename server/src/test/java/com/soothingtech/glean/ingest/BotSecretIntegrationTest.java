package com.soothingtech.glean.ingest;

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

import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 机器人回调共享密钥：配置非空时必须匹配请求头，否则 403；
 * 未配置时保持不校验（该默认行为由其它既有测试覆盖）。
 */
@SpringBootTest
@ActiveProfiles("test")
@TestPropertySource(properties = "glean.ingest.bot.webhook-secret=test-secret-123")
class BotSecretIntegrationTest {

    private static final String HEADER = "X-Glean-Bot-Secret";
    private static final String SECRET = "test-secret-123";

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

    @Test
    void callbackRequiresMatchingSecret() throws Exception {
        String phone = "135" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        String token = login(phone);
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"level\":\"L2\"}"))
                .andExpect(status().isOk());

        // 缺头 → 403 E5002
        MvcResult missing = postCallback(token, null, "miss-1");
        assertThat(missing.getResponse().getStatus()).isEqualTo(403);
        assertThat(code(missing)).isEqualTo("E5002");

        // 错误值 → 403
        MvcResult wrong = postCallback(token, "wrong", "miss-2");
        assertThat(wrong.getResponse().getStatus()).isEqualTo(403);

        // 正确值 → 通过
        MvcResult ok = postCallback(token, SECRET, "ok-1");
        assertThat(ok.getResponse().getStatus()).isEqualTo(200);
        assertThat(code(ok)).isEqualTo("0");
    }

    private MvcResult postCallback(String token, String secret, String messageId) throws Exception {
        var builder = org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                .post("/api/v1/ingest/bot/qq")
                .header("Authorization", "Bearer " + token)
                .contentType(MediaType.APPLICATION_JSON)
                .content("{\"post_type\":\"message\",\"message_type\":\"group\","
                        + "\"message_id\":\"" + messageId + "\",\"group_id\":\"g-1\","
                        + "\"user_id\":\"u-1\",\"raw_message\":\"取快递 " + messageId + "\"}");
        if (secret != null) {
            builder = builder.header(HEADER, secret);
        }
        return mockMvc.perform(builder).andReturn();
    }

    private String code(MvcResult res) throws Exception {
        JsonNode body = objectMapper.readTree(res.getResponse().getContentAsString());
        return body.path("code").asString();
    }

    private String login(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-secret\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
    }

}