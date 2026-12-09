package com.soothingtech.glean.task.event;

import com.soothingtech.glean.task.app.TaskService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 订阅采集侧发布的 MessageIngested 事件，把片段变成任务（5.4.2）。
 *
 * <p>本切片只做「原样搬运」：标题取原文，状态 CANDIDATE，置信度 0。
 * 抽取、归一化、分流由后续切片填充。
 */
@Component
public class MessageIngestedConsumer {

    /** 与采集侧 MessageIngestedOutboxPublisher.STREAM_KEY 对齐的事件契约 */
    static final String STREAM_KEY = "glean:events:message_ingested";
    static final String GROUP_NAME = "glean-task-group";
    private static final String CONSUMER_NAME = "task-worker-1";

    private static final Logger log = LoggerFactory.getLogger(MessageIngestedConsumer.class);

    private final StringRedisTemplate redis;
    private final TaskService taskService;

    public MessageIngestedConsumer(StringRedisTemplate redis, TaskService taskService) {
        this.redis = redis;
        this.taskService = taskService;
    }

    @PostConstruct
    public void ensureConsumerGroup() {
        log.info("任务消费组初始化开始 stream={} group={}", STREAM_KEY, GROUP_NAME);
        try {
            createGroupOrInitStream();
            log.info("任务消费组初始化完成");
        } catch (RuntimeException e) {
            // 消费组已存在（BUSYGROUP）等情况，消费时再兜底
            log.warn("初始化任务消费组失败: {}", e.getMessage(), e);
        }
    }

    /**
     * XGROUP CREATE 要求 stream 已存在。首次部署或事件流被清空时，
     * 先写入一条哨兵以保证 key 存在，再把消费组建在 0-0（从头消费）。
     * 哨兵没有 userId/messageId，消费端会跳过并确认。
     */
    private void createGroupOrInitStream() {
        if (Boolean.FALSE.equals(redis.hasKey(STREAM_KEY))) {
            Map<String, String> sentinel = new java.util.LinkedHashMap<>();
            sentinel.put("eventType", "Sentinel");
            redis.opsForStream().add(
                    org.springframework.data.redis.connection.stream.StreamRecords
                            .mapBacked(sentinel).withStreamKey(STREAM_KEY));
        }
        redis.opsForStream().createGroup(STREAM_KEY, ReadOffset.from("0-0"), GROUP_NAME);
    }

    @Scheduled(fixedDelay = 2000)
    public void pollStream() {
        try {
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                    Consumer.from(GROUP_NAME, CONSUMER_NAME),
                    StreamReadOptions.empty().count(20),
                    StreamOffset.create(STREAM_KEY, ReadOffset.lastConsumed()));
            if (records == null || records.isEmpty()) {
                return;
            }
            for (MapRecord<String, Object, Object> record : records) {
                try {
                    handle(record.getValue());
                    redis.opsForStream().acknowledge(STREAM_KEY, GROUP_NAME, record.getId());
                } catch (RuntimeException e) {
                    log.warn("处理 MessageIngested 失败 recordId={}", record.getId(), e);
                }
            }
        } catch (RuntimeException e) {
            if (causedByMissingGroup(e)) {
                // 事件流被清空或首次部署：重建消费组后下一轮继续
                try {
                    createGroupOrInitStream();
                    log.info("已重建任务消费组，下一轮继续消费");
                } catch (RuntimeException ex) {
                    log.warn("重建任务消费组失败: {}", ex.getMessage());
                }
            } else {
                log.warn("轮询任务事件流失败: {}", e.getMessage());
            }
        }
    }

    /** 沿异常链判断是否「消费组/键不存在」，只有这种才需要重建 */
    private static boolean causedByMissingGroup(Throwable error) {
        Throwable current = error;
        while (current != null) {
            String message = current.getMessage();
            if (message != null && (message.contains("NOGROUP") || message.contains("no such key"))) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    void handle(Map<Object, Object> payload) {
        String userIdRaw = str(payload.get("userId"));
        String messageIdRaw = str(payload.get("messageId"));
        if (userIdRaw == null || messageIdRaw == null) {
            return;
        }
        String text = str(payload.get("text"));
        OffsetDateTime capturedAt = parseTime(str(payload.get("capturedAt")));
        taskService.createFromFragment(
                UUID.fromString(userIdRaw), UUID.fromString(messageIdRaw), text, capturedAt);
    }

    private static OffsetDateTime parseTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return OffsetDateTime.parse(raw);
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }
}
