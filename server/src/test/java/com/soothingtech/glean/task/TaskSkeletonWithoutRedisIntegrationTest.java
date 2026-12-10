package com.soothingtech.glean.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 消费链路对 Redis 读取不可用的容错断言：消息已投递、任务可能迟到，但绝不能丢。
 *
 * <p>做法不是 mock 流操作，而是把应用里那个 {@link StringRedisTemplate} 的连接工厂在测试中途
 * 换成指向一台"没人监听"的 Redis 端口——这等价于线上 Redis 挂掉/连不上时消费端线程的真实处境
 * （XREADGROUP 抛异常 → NOGROUP 重建也失败 → 本轮空转）。随后恢复连接工厂，事件应当照常被消费。
 *
 * <p>数据库与 Redis 均来自 {@code infra/docker-compose.yml}，库为集成测试专用库
 * {@code glean_task_test}（application-test.yml + TestDataSourceConfig），不碰开发库 {@code glean}。
 */
@TestPropertySource(properties = "glean.task.consumer-enabled=true")
@SpringBootTest
@ActiveProfiles("test")
class TaskSkeletonWithoutRedisIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redis;

    private MockMvc mockMvc;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        // 每次 JVM 唯一的消费组后缀 + 不拉起 external（返修 R1）
        TestSuiteIsolation.register(registry);
    }

    @BeforeEach
    void setup() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void messageSurvivesRedisOutageAndBecomesTaskAfterRecovery() throws Exception {
        // 不再 assumeTrue 跳过：环境缺失必须让测试失败（见返修 T1）
        assertThat(TestDataSourceConfig.resolveUrl()).endsWith("/" + TestDataSourceConfig.TARGET_DATABASE);

        // 1. 正常投递，记下 messageId
        String phone = "135" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        AuthSession session = loginAs(phone);
        String text = "周六上午去图书馆还书 " + phone.substring(4, 8);
        MvcResult manualRes = mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + session.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("text", text, "channel", "TEXT"))))
                .andExpect(status().isOk())
                .andReturn();
        String messageId = objectMapper.readTree(manualRes.getResponse().getContentAsString())
                .path("data").path("messageId").asString();

        // 2. 制造"读不到 Redis"的窗口：把连接工厂换成没人监听的端口
        RedisConnectionFactory original = (RedisConnectionFactory) ReflectionTestUtils
                .getField(redis, "connectionFactory");
        LettuceConnectionFactory broken = null;
        try {
            LettuceConnectionFactory down = new LettuceConnectionFactory("127.0.0.1", 6399);
            down.afterPropertiesSet();
            down.start();
            broken = down;
            ReflectionTestUtils.setField(redis, "connectionFactory", down);
            // 确认窗口真的生效：此时对 Redis 的任何操作都应当失败
            boolean failedAsExpected;
            try {
                redis.opsForValue().get("probe");
                failedAsExpected = false;
            } catch (RuntimeException expected) {
                failedAsExpected = true;
            }
            assertThat(failedAsExpected)
                    .as("中断窗口必须真实生效：此时访问 Redis 应当抛异常")
                    .isTrue();
            // 让消费线程在不可用窗口里空转两轮（fixedDelay = 2000）
            Thread.sleep(5000);
        } finally {
            ReflectionTestUtils.setField(redis, "connectionFactory", original);
            if (broken != null) {
                broken.destroy();
            }
        }

        // 3. 恢复后，任务仍必须出现（事件在 stream 里，不会因为一次读失败而丢）
        String body = null;
        for (int i = 0; i < 20; i++) {
            Thread.sleep(1000);
            MvcResult listRes = mockMvc.perform(get("/api/v1/tasks")
                            .header("Authorization", "Bearer " + session.accessToken()))
                    .andExpect(status().isOk())
                    .andReturn();
            body = listRes.getResponse().getContentAsString();
            if (body.contains(messageId)) {
                break;
            }
        }
        assertThat(body).contains(messageId);

        // 4. 详情能取回原文
        String taskId = objectMapper.readTree(body).path("data").path("items").get(0).path("id").asString();
        MvcResult detailRes = mockMvc.perform(get("/api/v1/tasks/" + taskId)
                        .header("Authorization", "Bearer " + session.accessToken()))
                .andExpect(status().isOk())
                .andReturn();
        assertThat(detailRes.getResponse().getContentAsString()).contains(text);
    }

    private AuthSession loginAs(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"%s\"}".formatted(phone)))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"phone":"%s","code":"123456","deviceId":"test-dev-task","platform":"Web"}
                                """.formatted(phone)))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mockMvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new AuthSession(userId, token);
    }

    private record AuthSession(UUID userId, String accessToken) {
    }
}