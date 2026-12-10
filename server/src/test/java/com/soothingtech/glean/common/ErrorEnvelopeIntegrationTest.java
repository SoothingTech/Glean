package com.soothingtech.glean.common;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 错误重派不应被安全链吞成 401（实测：不存在的路径也返回「未认证」）。
 * 同时 404/405 要遵循全站 {code,message} 信封。
 */
@SpringBootTest
@ActiveProfiles("test")
class ErrorEnvelopeIntegrationTest {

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

    /**
     * 错误重派在真实容器里是这样走：请求没有 handler → ERROR dispatch 到 /error。
     * MockMvc 不做容器级 dispatch，这里直接把错误属性塞给 /error 驱动，
     * 真实状态码已在运行中的服务上验证过（见 PR 里的 curl 证据）。
     */
    @Test
    void errorDispatchRendersEnvelope() throws Exception {
        // 故意**不带 token**：能过说明 /error 与 ERROR dispatch 确实放行了；
        // 若只带 token，把 SecurityConfig 改动整段回滚也照样绿（审查指出过）
        MvcResult res = mockMvc.perform(get("/error")
                        .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE, 404)
                        .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_REQUEST_URI, "/api/v1/nope"))
                .andExpect(status().isNotFound())
                .andReturn();
        String raw = res.getResponse().getContentAsString();
        var body = objectMapper.readTree(raw);
        assertThat(body.path("code").asString()).as("body=%s", raw).isEqualTo("E9001");
        assertThat(body.path("message").asString()).as("body=%s", raw).contains("接口不存在");
    }

    /** 500 只回通用文案：不能把异常类名/消息带出去 */
    @Test
    void serverErrorDoesNotLeakExceptionDetails() throws Exception {
        MvcResult res = mockMvc.perform(get("/error")
                        .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE, 500)
                        .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_EXCEPTION,
                                new IllegalStateException("数据库密码是 hunter2")))
                .andExpect(status().isInternalServerError())
                .andReturn();
        String raw = res.getResponse().getContentAsString();
        assertThat(raw).doesNotContain("hunter2").doesNotContain("IllegalStateException");
        assertThat(objectMapper.readTree(raw).path("code").asString()).isEqualTo("E9000");
    }

    /** 403 用 E5002 而不是 E9001 */
    @Test
    void forbiddenUsesForbiddenCode() throws Exception {
        MvcResult res = mockMvc.perform(get("/error")
                        .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE, 403))
                .andExpect(status().isForbidden())
                .andReturn();
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("code").asString()).isEqualTo("E5002");
    }

    /** URI 里的控制字符不能原样回显 */
    @Test
    void reflectedUriIsSanitized() throws Exception {
        MvcResult res = mockMvc.perform(get("/error")
                        .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_STATUS_CODE, 404)
                        .requestAttr(jakarta.servlet.RequestDispatcher.ERROR_REQUEST_URI, "/bad\u0000\u0007path"))
                .andExpect(status().isNotFound())
                .andReturn();
        assertThat(res.getResponse().getContentAsString()).doesNotContain("\u0000").doesNotContain("\u0007");
    }

    @Test
    void unsupportedMethodIsNotMaskedAs401() throws Exception {
        String token = login();
        mockMvc.perform(get("/api/v1/auth/sms-code").header("Authorization", "Bearer " + token))
                .andExpect(status().isMethodNotAllowed());
    }

    @Test
    void protectedPathWithoutTokenStill401() throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/not-a-route"))
                .andExpect(status().isUnauthorized())
                .andReturn();
        assertThat(objectMapper.readTree(res.getResponse().getContentAsString())
                .path("code").asString()).isEqualTo("E5001");
    }

    @Test
    void healthStaysPublic() throws Exception {
        mockMvc.perform(get("/actuator/health")).andExpect(status().isOk());
    }

    private String login() throws Exception {
        String phone = 137 + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mockMvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dev-err\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk()).andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
    }

    private record Session(String token) { }
}