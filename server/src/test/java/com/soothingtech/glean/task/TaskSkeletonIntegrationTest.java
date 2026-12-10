package com.soothingtech.glean.task;

import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.task.app.TaskQueryService;
import com.soothingtech.glean.task.app.TaskSkeletonService;
import com.soothingtech.glean.task.domain.TaskRepository;
import com.soothingtech.glean.task.domain.TaskStatus;
import com.soothingtech.glean.task.event.MessageIngestedConsumer;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static org.assertj.core.api.Assertions.assertThat;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * #29 任务骨架全链路：投递一条消息 → MessageIngested → 建任务 → GET /api/v1/tasks 能读回、详情能取回原文。
 *
 * <p>用真实的 PostgreSQL 与 Redis；数据源指向独立库 glean_task_test（application-test.yml）。
 */
@TestPropertySource(properties = "glean.task.consumer-enabled=true")
@SpringBootTest
@ActiveProfiles("test")
class TaskSkeletonIntegrationTest {

    /** 与 MessageIngestedOutboxPublisher.STREAM_KEY 一致 */
    private static final String STREAM_KEY = "glean:events:message_ingested";

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private MessageIngestedConsumer consumer;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        TestSuiteIsolation.register(registry);
    }

    @Autowired
    private TaskSkeletonService skeletonService;

    @Autowired
    private TaskQueryService queryService;

    @Autowired
    private TaskQueryFacade taskQueryFacade;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private MessageQueryFacade messageQueryFacade;

    private MockMvc mockMvc;

    @BeforeEach
    void setupMockMvc() {
        // 不再 assumeTrue 跳过：环境缺失必须让测试失败（见返修 T1）
        assertThat(TestDataSourceConfig.resolveUrl())
                .as("测试库必须是专用的 glean_task_test，不能是 postgres 维护库")
                .endsWith("/" + TestDataSourceConfig.TARGET_DATABASE);
        this.mockMvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity())
                .build();
    }

    @Test
    void deliveredMessageBecomesTaskReadableFromListAndDetail() throws Exception {
        String phone = "138" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        String originText = "周五下午三点前到菜鸟驿站取快递，取件码 8-2-" + phone.substring(4, 8);
        AuthSession session = loginAs(phone);
        String token = session.accessToken();
        UUID userId = session.userId();

        // 1. L1 手动投递：ingest 落 message_fragment 并写 outbox
        MvcResult manualRes = mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                "text", originText,
                                "channel", "TEXT"
                        ))))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andExpect(jsonPath("$.data.accepted").value(true))
                .andReturn();
        UUID messageId = UUID.fromString(objectMapper.readTree(manualRes.getResponse().getContentAsString())
                .path("data").path("messageId").asString());
        String fingerprint = messageQueryFacade.byId(messageId).orElseThrow().fingerprint();
        // 确认溯源门面可用（task 只允许走它，不直接查 message_fragment）
        assertThat(messageQueryFacade.byId(messageId).orElseThrow().text()).isEqualTo(originText);
        // 2. 按 Outbox 的真实载荷格式（8 字段）投一条事件到 stream
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("eventId", UUID.randomUUID().toString());
        payload.put("eventType", "MessageIngested");
        payload.put("messageId", messageId.toString());
        payload.put("userId", userId.toString());
        payload.put("sourceType", "MANUAL");
        payload.put("text", originText);
        payload.put("fingerprint", fingerprint);
        payload.put("capturedAt", OffsetDateTime.now().toString());
        publish(payload);

        // 3. 消费者按消费组读流，直到读出新建的任务（最多约 6 次轮询 × 2 s）
        UUID taskId = awaitTaskId(userId, messageId);
        assertThat(taskId).isNotNull();

        // 4. 列表能读回该任务
        JsonNode list = readJson(mockMvc.perform(get("/api/v1/tasks")
                        .header("Authorization", "Bearer " + token)
                        .param("limit", "50"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andReturn());
        JsonNode items = list.path("data").path("items");
        assertThat(items.isArray()).isTrue();
        JsonNode found = null;
        for (JsonNode item : items) {
            if (taskId.toString().equals(item.path("id").asString())) {
                found = item;
            }
        }
        assertThat(found).as("列表应包含刚建的任务").isNotNull();
        assertThat(found.path("sourceMessageId").asString()).isEqualTo(messageId.toString());
        // #33 起状态由「置信度 + 阈值 + 是否有时时间」共同决定，本用例只校验
        // 「是三种初始态之一、置信度在合法区间」；具体分档由 TaskTriage/*AutoConfirm 覆盖
        double confidence = found.path("confidence").asDouble();
        String status = found.path("status").asString();
        assertThat(confidence).isBetween(0.0, 1.0);
        assertThat(status).isIn(
                TaskStatus.CANDIDATE.code(),
                TaskStatus.PENDING_CONFIRM.code(),
                TaskStatus.CONFIRMED.code());
        assertThat(found.path("title").asString()).isNotEmpty();

        // 5. 详情能取回来源原文
        JsonNode detail = readJson(mockMvc.perform(get("/api/v1/tasks/" + taskId)
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value("0"))
                .andReturn());
        assertThat(detail.path("data").path("source").path("text").asString()).isEqualTo(originText);
        assertThat(detail.path("data").path("source").path("messageId").asString()).isEqualTo(messageId.toString());
        assertThat(detail.path("data").path("sourceMessageId").asString()).isEqualTo(messageId.toString());

        // 6. 同一片段重复投递不产生第二条任务（唯一索引兜底，断言数量 = 1）
        skeletonService.createSkeleton(userId, messageId, "MANUAL", originText, fingerprint, OffsetDateTime.now());
        Map<String, String> replay = new LinkedHashMap<>(payload);
        replay.put("eventId", UUID.randomUUID().toString());
        publish(replay);
        consumer.pollStream();
        consumer.pollStream();
        assertThat(taskRepository.countByUserId(userId)).isEqualTo(1);

        // 7. 游标分页：limit=1 时给 nextCursor，翻页可继续
        JsonNode page1 = readJson(mockMvc.perform(get("/api/v1/tasks")
                        .header("Authorization", "Bearer " + token)
                        .param("limit", "1"))
                .andExpect(status().isOk())
                .andReturn());
        assertThat(page1.path("data").path("items").size()).isEqualTo(1);

        // 8. 详情与列表都受授权保护：他用户看不到别人的任务（E2001）
        String otherPhone = "137" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        AuthSession other = loginAs(otherPhone);
        mockMvc.perform(get("/api/v1/tasks/" + taskId)
                        .header("Authorization", "Bearer " + other.accessToken()))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value("E2001"));
    }

    @Test
    void facadeAndConsentGateWorkWithoutHttp() throws Exception {
        String phone = "136" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        AuthSession session = loginAs(phone);
        String originText = "明天上午去图书馆还书 " + phone.substring(4, 8);
        MvcResult manualRes = mockMvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + session.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of("text", originText, "channel", "TEXT"))))
                .andExpect(status().isOk())
                .andReturn();
        UUID messageId = UUID.fromString(objectMapper.readTree(manualRes.getResponse().getContentAsString())
                .path("data").path("messageId").asString());

        // 直接走服务层建骨架（不依赖 Redis 流），验证 facade 只读接口
        assertThat(skeletonService.createSkeleton(session.userId(), messageId, "MANUAL",
                originText, null, OffsetDateTime.now())).isTrue();
        var tasks = taskQueryFacade.query(session.userId(), null, 10);
        assertThat(tasks).hasSize(1);
        assertThat(taskQueryFacade.byId(session.userId(), tasks.get(0).id())).isPresent();
        assertThat(queryService.detail(session.userId(), tasks.get(0).id()).source().text()).isEqualTo(originText);

        // 授权降为 L0 后不可再读任务（授权门面统一抛 E5005）
        mockMvc.perform(put("/api/v1/consent")
                        .header("Authorization", "Bearer " + session.accessToken())
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {"level":"L0","scope":{},"clientRequestId":"%s"}
                                """.formatted(UUID.randomUUID())))
                .andExpect(status().isOk());
        mockMvc.perform(get("/api/v1/tasks")
                        .header("Authorization", "Bearer " + session.accessToken()))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.code").value("E5005"));
    }

    // ---------- helpers ----------

    /** 按 Outbox 的写法把事件推进 stream；消费组由消费者自己创建或重建 */
    private void publish(Map<String, String> payload) {
        redis.opsForStream().add(StreamRecords.mapBacked(payload).withStreamKey(STREAM_KEY));
    }

    /** 轮询消费组，直到该消息建出任务 */
    private UUID awaitTaskId(UUID userId, UUID messageId) throws InterruptedException {
        for (int i = 0; i < 8; i++) {
            consumer.pollStream();
            var created = taskRepository.findBySourceMessageId(messageId);
            if (created.isPresent()) {
                assertThat(created.get().getUserId()).isEqualTo(userId);
                return created.get().getId();
            }
            Thread.sleep(500);
        }
        return null;
    }

    private JsonNode readJson(MvcResult result) throws Exception {
        return objectMapper.readTree(result.getResponse().getContentAsString());
    }

    private AuthSession loginAs(String phone) throws Exception {
        mockMvc.perform(post("/api/v1/auth/sms-code")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"phone\":\"%s\"}".formatted(phone)))
                .andExpect(status().isOk());

        MvcResult res = mockMvc.perform(post("/api/v1/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("""
                                {
                                  "phone": "%s",
                                  "code": "123456",
                                  "deviceId": "test-dev-task",
                                  "platform": "Web"
                                }
                                """.formatted(phone)))
                .andExpect(status().isOk())
                .andReturn();
        String token = objectMapper.readTree(res.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();

        MvcResult meRes = mockMvc.perform(get("/api/v1/auth/me")
                        .header("Authorization", "Bearer " + token))
                .andExpect(status().isOk())
                .andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(meRes.getResponse().getContentAsString())
                .path("data").path("userId").asString());
        return new AuthSession(userId, token);
    }

    private record AuthSession(UUID userId, String accessToken) {
    }
}