package com.soothingtech.glean.task.event;

import com.soothingtech.glean.ingest.event.MessageIngestedOutboxPublisher;
import com.soothingtech.glean.task.TestDataSourceConfig;
import com.soothingtech.glean.task.TestSuiteIsolation;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.TestPropertySource;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 返修 C1 的验收：消费失败的记录留在 pending，空闲超过门槛后被 claim 重试；
 * 投递次数超过上限后进入死信流，不再无限重试。
 *
 * <p>断言只针对本用例自己写入的那条 recordId，不受其他用例/后台调度遗留记录影响。
 */
@TestPropertySource(properties = "glean.task.consumer-enabled=true")
@SpringBootTest
@ActiveProfiles("test")
class ConsumerRetryTest {

    /** 本 JVM 的独立事件流（TestSuiteIsolation 注入） */
    private static final String STREAM = com.soothingtech.glean.task.TestSuiteIsolation.STREAM_KEY;
    private static final String WORKER = MessageIngestedConsumer.class.getSimpleName();

    @Autowired
    private StringRedisTemplate redis;

    @Autowired
    private MessageIngestedConsumer consumer;

    @DynamicPropertySource
    static void isolate(DynamicPropertyRegistry registry) {
        TestSuiteIsolation.register(registry);
    }

    /** 只查本用例这条记录是否还在 pending */
    private boolean stillPending(RecordId id) {
        PendingMessages pending = redis.opsForStream()
                .pending(STREAM, consumer.groupName(), Range.unbounded(), 200);
        for (PendingMessage message : pending) {
            if (message.getId().equals(id)) {
                return true;
            }
        }
        return false;
    }

    private RecordId deliverWithoutAck() {
        consumer.ensureConsumerGroup();
        Map<String, String> payload = new LinkedHashMap<>();
        payload.put("eventId", UUID.randomUUID().toString());
        payload.put("eventType", "MessageIngested");
        payload.put("messageId", UUID.randomUUID().toString());
        payload.put("userId", UUID.randomUUID().toString());
        payload.put("sourceType", "MANUAL");
        payload.put("text", "C1 重试验证 " + UUID.randomUUID());
        payload.put("fingerprint", "fp:" + UUID.randomUUID());
        payload.put("capturedAt", OffsetDateTime.now().toString());
        RecordId id = redis.opsForStream().add(StreamRecords.mapBacked(payload).withStreamKey(STREAM));

        // 读出来但故意不 ack —— 模拟"处理失败"留下的 pending
        redis.opsForStream().read(Consumer.from(consumer.groupName(), WORKER),
                StreamReadOptions.empty().count(100),
                StreamOffset.create(STREAM, ReadOffset.lastConsumed()));
        return id;
    }

    @Test
    void staleePendingIsClaimedAndAcknowledged() throws Exception {
        RecordId id = deliverWithoutAck();
        assertThat(stillPending(id)).as("记录应先留在 pending").isTrue();

        // 说明：@Scheduled(2000ms) 的后台消费也会回收 pending，所以这里不假设"只有我们回收"。
        // 关键是——这条记录最终必须被处理掉（ack），而不是永远卡在 pending。
        long deadline = System.currentTimeMillis() + 15_000;
        while (stillPending(id) && System.currentTimeMillis() < deadline) {
            consumer.reclaimStalePending();
            Thread.sleep(300);
        }

        assertThat(stillPending(id))
                .as("超过空闲门槛后，pending 记录必须被 claim 重试并最终 ack，不能永远滞留")
                .isFalse();
    }

    @Test
    void recordExceedingMaxAttemptsGoesToDeadLetter() throws Exception {
        RecordId id = deliverWithoutAck();

        // 反复 claim 不 ack，把投递次数推过 max-delivery-attempts(2)
        for (int i = 0; i < 3; i++) {
            redis.opsForStream().claim(STREAM, consumer.groupName(), WORKER, Duration.ZERO, id);
            Thread.sleep(50);
        }
        // 轮询到超时，而不是"睡固定时长 + 猜一次"：后台 @Scheduled(2000ms) 与测试线程
        // 在抢同一个 claim 窗口，固定 sleep 会偶发失败（评审 P77-3）。
        long deadline = System.currentTimeMillis() + 15_000;
        while (stillPending(id) && System.currentTimeMillis() < deadline) {
            consumer.reclaimStalePending();
            Thread.sleep(200);
        }

        assertThat(stillPending(id)).as("毒消息不应永远留在 pending").isFalse();
        assertThat(deadLetterIds()).as("毒消息应进入死信流").contains(id.getValue());
    }

    private java.util.Set<String> deadLetterIds() {
        java.util.Set<String> ids = new java.util.HashSet<>();
        var records = redis.opsForStream().range(consumer.deadLetterStream(), Range.unbounded());
        if (records != null) {
            for (var record : records) {
                Object original = record.getValue().get("originalId");
                if (original != null) {
                    ids.add(String.valueOf(original));
                }
            }
        }
        return ids;
    }
}