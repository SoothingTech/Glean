package com.soothingtech.glean.task.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.task.TestDataSourceConfig;
import com.soothingtech.glean.task.TestSuiteIsolation;
import com.soothingtech.glean.task.domain.TaskRepository;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.test.web.servlet.setup.SecurityMockMvcConfigurers;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.context.WebApplicationContext;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 返修 N2 的验收：并发向同一 {@code source_message_id} 建任务时，
 * 只产生 1 条任务，且**不抛非预期异常**（唯一索引冲突应被当作"重复，忽略"）。
 *
 * <p>不走 HTTP，直接并发调用 {@code createSkeleton}，让多次调用真正撞上唯一索引
 * {@code uq_task_fragment}；HTTP 层在真实消费链路里已由 {@code ConsumerRetryTest} 覆盖。
 */
@SpringBootTest
@ActiveProfiles("test")
class DuplicateTaskConcurrencyTest {

    @Autowired
    private TaskSkeletonService skeletonService;

    @Autowired
    private TaskRepository taskRepository;

    @Autowired
    private WebApplicationContext wac;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        TestSuiteIsolation.register(registry);
    }

    @Test
    void concurrentDuplicateDeliveriesCreateExactlyOneTask() throws Exception {
        assertThat(TestDataSourceConfig.resolveUrl()).endsWith("/" + TestDataSourceConfig.TARGET_DATABASE);

        // 1. 造一个用户并投递一条消息，拿到真实 messageId
        MockMvc mvc = MockMvcBuilders.webAppContextSetup(wac)
                .apply(SecurityMockMvcConfigurers.springSecurity()).build();
        String phone = "131" + String.format("%08d", ThreadLocalRandom.current().nextInt(100_000_000));
        mvc.perform(post("/api/v1/auth/sms-code").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\"}")).andExpect(status().isOk());
        MvcResult login = mvc.perform(post("/api/v1/auth/login").contentType(MediaType.APPLICATION_JSON)
                .content("{\"phone\":\"" + phone + "\",\"code\":\"123456\",\"deviceId\":\"dup\","
                        + "\"platform\":\"Web\"}"))
                .andExpect(status().isOk()).andReturn();
        String token = objectMapper.readTree(login.getResponse().getContentAsString())
                .path("data").path("accessToken").asString();
        MvcResult me = mvc.perform(get("/api/v1/auth/me").header("Authorization", "Bearer " + token))
                .andExpect(status().isOk()).andReturn();
        UUID userId = UUID.fromString(objectMapper.readTree(me.getResponse().getContentAsString())
                .path("data").path("userId").asString());

        MvcResult manual = mvc.perform(post("/api/v1/ingest/manual")
                        .header("Authorization", "Bearer " + token)
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(objectMapper.writeValueAsString(Map.of(
                                // 用能命中规则初筛的文本：非初筛消息在大模型关闭时会被 TaskSkeletonService 跳过，
                                // 本用例要测的是并发撞唯一索引的路径。
                                "text", "明天下午三点前取快递 " + phone, "channel", "TEXT"))))
                .andExpect(status().isOk()).andReturn();
        UUID messageId = UUID.fromString(objectMapper.readTree(manual.getResponse().getContentAsString())
                .path("data").path("messageId").asString());

        // 2. 并发调用 8 次建任务
        int threads = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        List<Future<Boolean>> futures = new ArrayList<>();
        List<Throwable> unexpected = new ArrayList<>();
        java.util.concurrent.atomic.AtomicInteger uniqueHit = new java.util.concurrent.atomic.AtomicInteger();
        try {
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    try {
                        return skeletonService.createSkeleton(userId, messageId, "MANUAL",
                                "明天下午三点前取快递", "fp:" + messageId, null);
                    } catch (DuplicateTaskException e) {
                        // 预期内：唯一索引拦下并发重复，属于"重复，忽略"
                        uniqueHit.incrementAndGet();
                        return false;
                    }
                }));
            }
            start.countDown();
            for (Future<Boolean> f : futures) {
                try {
                    f.get(30, TimeUnit.SECONDS);
                } catch (Exception e) {
                    if (e.getCause() instanceof DuplicateTaskException) {
                        continue;
                    }
                    unexpected.add(e.getCause() == null ? e : e.getCause());
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(uniqueHit.get())
                .as("必须真的撞到 uq_task_fragment（否则本用例没测到 N2 的关键路径）")
                .isPositive();
        assertThat(unexpected).as("并发重复投递不应抛非预期异常").isEmpty();
        assertThat(taskRepository.countByUserId(userId)).as("只应产生 1 条任务").isEqualTo(1);
        assertThat(taskRepository.findBySourceMessageId(messageId)).isPresent();
    }
}