package com.soothingtech.glean.task;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 任务骨架（tracer bullet）：
 * 投递一条消息 → 片段入库 → 事件被消费 → 任务可查询 → 详情能取回原文。
 */
@SpringBootTest
class TaskSkeletonIntegrationTest {

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private org.springframework.data.redis.core.StringRedisTemplate redis;

    private MockMvc mockMvc;

    /**
     * 每个用例前清空事件流：共享 Redis 里会残留上一轮的事件（可能指向已删除的用户），
     * 清空后消费者会重建消费组，只处理本次投递产生的事件。
     */
    @BeforeEach
    void setUp() {
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
        redis.delete("glean:events:message_ingested");
    }

    @Test
    void ingestedMessageBecomesQueryableTask() throws Exception {
        String phone = "134" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        String token = login(phone);
        String text = "明天下午三点前把快递取了";

        assertThat(postManual(token, text)).isEqualTo("0");

        JsonNode task = awaitFirstTask(token);
        assertThat(task.path("title").asString()).isEqualTo(text);
        assertThat(task.path("status").asString()).isEqualTo("CANDIDATE");
        assertThat(task.path("fragmentId").asString()).isNotBlank();

        // 详情带来源原文
        MvcResult detailRes = mockMvc.perform(get("/api/v1/tasks/" + task.path("id").asString())
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode detail = objectMapper.readTree(detailRes.getResponse().getContentAsString()).path("data");
        assertThat(detail.path("sourceText").asString()).isEqualTo(text);

        // 同一条消息重复投递：仍只有一条任务
        postManual(token, text);
        Thread.sleep(2500);
        assertThat(taskCount(token)).isEqualTo(1);
    }

    private String postManual(String token, String text) throws Exception {
        MvcResult res = mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"text\":\"" + text + "\",\"channel\":\"MANUAL\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("code").asString();
    }

    private JsonNode awaitFirstTask(String token) throws Exception {
        for (int i = 0; i < 20; i++) {
            JsonNode items = tasks(token).path("items");
            if (items.isArray() && !items.isEmpty()) {
                return items.get(0);
            }
            Thread.sleep(500);
        }
        throw new AssertionError("10 秒内没有出现任务");
    }

    private int taskCount(String token) throws Exception {
        JsonNode items = tasks(token).path("items");
        return items.isArray() ? items.size() : 0;
    }

    private JsonNode tasks(String token) throws Exception {
        MvcResult res = mockMvc.perform(get("/api/v1/tasks")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString()).path("data");
    }

    private String login(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\"}"))
                .andExpect(status().isOk());
        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\","
                                + "\"deviceId\":\"dev-task\",\"platform\":\"Web\"}"))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
    }
}
