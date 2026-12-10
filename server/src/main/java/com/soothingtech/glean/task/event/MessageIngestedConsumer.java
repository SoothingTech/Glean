package com.soothingtech.glean.task.event;

import com.soothingtech.glean.ingest.event.MessageIngestedOutboxPublisher;
import com.soothingtech.glean.task.app.DuplicateTaskException;
import com.soothingtech.glean.task.app.TaskSkeletonService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.connection.stream.StreamRecords;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 订阅 ingest 发布的 MessageIngested 领域事件（glean:events:message_ingested），
 * 为每条消息片段建一条任务（#29 骨架 + #30–#33 抽取）。
 *
 * <p>消费骨架照抄 {@code ConsentChangedConsumer}：createGroup + {@code @Scheduled(fixedDelay = 2000)}
 * + 手动 acknowledge + NOGROUP 重建。
 *
 * <p><b>失败重试（返修 C1）</b>：只靠 {@code lastConsumed} 读取时，处理抛异常的消息会永远滞留在 pending，
 * 既不会被再次读取，也不在 Outbox 补发范围内（Outbox 只补"发布失败"）。因此每轮在正常读取之前先做
 * XPENDING + XCLAIM：
 * <ol>
 *   <li>空闲超过 {@code claimIdleMillis} 仍未 ack 的记录 claim 回本消费者重试；</li>
 *   <li>投递次数达到 {@code maxDeliveryAttempts} 的视为毒消息，写入死信流后 ack，避免无限重试堵住通道。</li>
 * </ol>
 *
 * <p>幂等：Outbox 会重投（最多 10 次、15 s 补发）且不保证不重不漏，所以
 * ① Redis 按 eventId 置键去重；② 数据库 {@code uq_task_fragment} 唯一索引兜底。
 * 这两道针对"发布重复"；"消费失败"由上面的 claim 重试负责。
 */
@Component
public class MessageIngestedConsumer {

    /** 生产消费组名；测试环境可加后缀，避免与开发/其他测试抢同一组消息 */
    public static final String GROUP_NAME = "glean-task-group";

    /** 毒消息死信流 */
    /** 默认流 key；实际使用 {@link #streamKey}（可配置，测试可注入独立 key） */

    private static final String CONSUMER_NAME = MessageIngestedConsumer.class.getSimpleName();
    private static final String DEFAULT_STREAM_KEY = MessageIngestedOutboxPublisher.STREAM_KEY;

    /** 默认死信流；实际使用 {@link #deadLetterStream()} */
    public static final String DEAD_LETTER_STREAM = DEFAULT_STREAM_KEY + ":dead";
    private static final String EVT_IDEM_PREFIX = "task:evt:message_ingested:";
    private static final String EVENT_TYPE = MessageIngestedOutboxPublisher.EVENT_TYPE;
    private static final int PENDING_SCAN_LIMIT = 100;

    private static final Logger log = LoggerFactory.getLogger(MessageIngestedConsumer.class);

    private final StringRedisTemplate redis;
    private final TaskSkeletonService skeletonService;

    /** 实际使用的消费组名（可能带测试后缀） */
    private final String groupName;
    /** 仅测试用：关掉可避免同一 JVM 内多个上下文的后台消费者互相抢消息 */
    private final boolean consumerEnabled;

    /** pending 空闲多久后允许 claim 重试 */
    private final long claimIdleMillis;

    /** 最多投递几次，超过进死信 */
    private final int maxDeliveryAttempts;
    /** 事件流 key（可配置，测试按 JVM 注入独立 key） */
    private final String streamKey;

     public MessageIngestedConsumer(StringRedisTemplate redis,
                                   TaskSkeletonService skeletonService,
                                   @Value("${glean.task.consumer-group-suffix:${GLEAN_TASK_GROUP_SUFFIX:}}") String groupSuffix,
                                   @Value("${glean.task.claim-idle-seconds:60000}") long claimIdleMillis,
                                   @Value("${glean.task.max-delivery-attempts:3}") int maxDeliveryAttempts,
                                   @Value("${glean.events.message-ingested-key:glean:events:message_ingested}") String streamKey,
                                   @Value("${glean.task.consumer-enabled:true}") boolean consumerEnabled) {
        this.redis = redis;
        this.skeletonService = skeletonService;
        this.claimIdleMillis = claimIdleMillis;
        this.maxDeliveryAttempts = maxDeliveryAttempts;
        this.streamKey = streamKey;
        this.consumerEnabled = consumerEnabled;
        this.groupName = groupSuffix == null || groupSuffix.isBlank()
                ? GROUP_NAME
                : GROUP_NAME + "-" + groupSuffix.trim();
    }

    public String groupName() {
        return groupName;
    }

    /** 当前消费的事件流 key */
    public String streamKey() {
        return streamKey;
    }

    /** 死信流从事件流 key 派生，保证两者始终成对 */
    public String deadLetterStream() {
        return streamKey + ":dead";
    }

    @PostConstruct
    public void ensureConsumerGroup() {
        if (!consumerEnabled) {
            // 不建组：否则每个测试上下文都留一个空消费组，只增不减（评审 P77-1）
            // 生产误设 false 会静默停止建任务，启动时必须喊一声（评审 P77-4）
            log.warn("任务事件消费者已关闭（glean.task.consumer-enabled=false）：不会从事件流建任务，仅测试环境应如此");
            return;
        }
        try {
            redis.opsForStream().createGroup(streamKey, ReadOffset.from("0-0"), groupName);
        } catch (RuntimeException e) {
            // 常见原因：消费组已存在（BUSYGROUP）或 stream 暂未创建；忽略并在消费时再兜底
            log.debug("初始化 task 消费组状态: {}", e.getMessage());
        }
    }

    @Scheduled(fixedDelay = 2000)
    public void pollStream() {
        if (!consumerEnabled) {
            return;
        }
        try {
            // 1. 先回收超时未 ack 的记录（消费失败的重试通道）
            reclaimStalePending();

            // 2. 再读新消息
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                    Consumer.from(groupName, CONSUMER_NAME),
                    StreamReadOptions.empty().count(20),
                    StreamOffset.create(streamKey, ReadOffset.lastConsumed()));
            if (records == null || records.isEmpty()) {
                return;
            }
            for (MapRecord<String, Object, Object> record : records) {
                processAndAck(record.getId(), record.getValue());
            }
        } catch (RuntimeException e) {
            // 如果 stream 刚由 ingest 创建而消费组尚未建好，补建一次
            if (e.getMessage() != null && e.getMessage().contains("NOGROUP")) {
                ensureConsumerGroup();
            }
        }
    }

    /** 处理一条记录；成功则 ack，失败则留在 pending 等 claim 重试 */
    void processAndAck(RecordId recordId, Map<Object, Object> payload) {
        try {
            handleRecord(payload);
            redis.opsForStream().acknowledge(streamKey, groupName, recordId);
        } catch (RuntimeException ex) {
            // 不 ack：留在 pending，由 reclaimStalePending() 重试，超限后进死信
            log.warn("处理 MessageIngested 事件失败，保留在 pending 等待重试 recordId={}", recordId, ex);
        }
    }

    /** XPENDING + XCLAIM：空闲超时未 ack 的重试；投递次数超限的进死信 */
    void reclaimStalePending() {
        PendingMessages pending;
        try {
            pending = redis.opsForStream().pending(streamKey, groupName, Range.unbounded(), PENDING_SCAN_LIMIT);
        } catch (RuntimeException e) {
            // 消费组尚未建立等情况，交给正常读取的 NOGROUP 兜底
            return;
        }
        if (pending == null || pending.isEmpty()) {
            return;
        }

        List<RecordId> toClaim = new ArrayList<>();
        List<RecordId> poisoned = new ArrayList<>();
        for (PendingMessage message : pending) {
            long idle = message.getElapsedTimeSinceLastDelivery().toMillis();
            if (idle < claimIdleMillis) {
                continue;
            }
            if (message.getTotalDeliveryCount() >= maxDeliveryAttempts) {
                poisoned.add(message.getId());
            } else {
                toClaim.add(message.getId());
            }
        }

        for (RecordId id : toClaim) {
            List<MapRecord<String, Object, Object>> claimed;
            try {
                claimed = redis.opsForStream().claim(streamKey, groupName, CONSUMER_NAME,
                        Duration.ofMillis(claimIdleMillis), id);
            } catch (RuntimeException e) {
                log.warn("claim pending 消息失败 recordId={}", id, e);
                continue;
            }
            if (claimed == null || claimed.isEmpty()) {
                continue;
            }
            for (MapRecord<String, Object, Object> record : claimed) {
                log.info("重试 pending 消息 recordId={}", record.getId());
                processAndAck(record.getId(), record.getValue());
            }
        }

        for (RecordId id : poisoned) {
            moveToDeadLetter(id);
        }
    }

    /** 投递次数超限：写死信流后 ack，避免毒消息堵住通道 */
    private void moveToDeadLetter(RecordId id) {
        try {
            Map<String, String> dead = new LinkedHashMap<>();
            dead.put("originalId", id.getValue());
            dead.put("group", groupName);
            dead.put("reason", "EXCEEDED_MAX_DELIVERY_ATTEMPTS");
            dead.put("at", OffsetDateTime.now().toString());
            redis.opsForStream().add(StreamRecords.mapBacked(dead).withStreamKey(deadLetterStream()));
            redis.opsForStream().acknowledge(streamKey, groupName, id);
            log.error("消息超过最大投递次数（{}），已转入死信 recordId={}", maxDeliveryAttempts, id);
        } catch (RuntimeException e) {
            log.warn("转入死信失败，记录仍留在 pending recordId={}", id, e);
        }
    }

    /**
     * 处理一条流记录。载荷为 8 字段（MessageIngestedOutboxPublisher.java:54–61）。
     *
     * @return 是否新建了任务；幂等命中或载荷非法返回 false
     */
    boolean handleRecord(Map<Object, Object> raw) {
        String eventId = str(raw.get("eventId"));
        String eventType = str(raw.get("eventType"));
        String messageIdRaw = str(raw.get("messageId"));
        String userIdRaw = str(raw.get("userId"));

        if (eventType != null && !eventType.isBlank() && !EVENT_TYPE.equals(eventType)) {
            log.debug("忽略非 MessageIngested 事件 eventType={}", eventType);
            return false;
        }
        if (isBlank(messageIdRaw) || isBlank(userIdRaw)) {
            // 载荷不合法属于"处理成功但无意义"，直接消费掉，不参与重试
            log.warn("MessageIngested 载荷缺少 messageId 或 userId，丢弃 eventId={}", eventId);
            return false;
        }

        UUID messageId;
        UUID userId;
        OffsetDateTime capturedAt;
        try {
            messageId = UUID.fromString(messageIdRaw.trim());
            userId = UUID.fromString(userIdRaw.trim());
            capturedAt = parseCapturedAt(str(raw.get("capturedAt")));
        } catch (RuntimeException e) {
            log.warn("MessageIngested 载荷字段不合法，丢弃 eventId={}", eventId, e);
            return false;
        }

        if (!markFresh(eventId)) {
            log.debug("MessageIngested 事件重复 eventId={}", eventId);
            return false;
        }

        boolean created;
        try {
            created = skeletonService.createSkeleton(userId, messageId, str(raw.get("sourceType")),
                    str(raw.get("text")), str(raw.get("fingerprint")), capturedAt);
        } catch (DuplicateTaskException e) {
            // 并发重复投递：唯一索引已拦下，事务已回滚。这是"重复，忽略"，不是失败——
            // 不能抛出，否则会被当成待重试消息无限 claim（返修 N2）。
            log.debug("任务已存在，忽略重复投递 messageId={}", messageId);
            return false;
        } catch (RuntimeException e) {
            // 处理失败：释放幂等键，让 claim 重试时能重新处理
            release(eventId);
            throw e;
        }
        if (!created) {
            log.debug("消息片段已有任务，跳过 messageId={}", messageId);
        }
        return created;
    }

    /** 按 eventId 幂等，保留 24 小时；Redis 不可用时不阻断消费，交由唯一索引兜底 */
    private boolean markFresh(String eventId) {
        if (isBlank(eventId)) {
            return true;
        }
        try {
            Boolean fresh = redis.opsForValue().setIfAbsent(EVT_IDEM_PREFIX + eventId, "1", Duration.ofHours(24));
            return !Boolean.FALSE.equals(fresh);
        } catch (RuntimeException e) {
            log.debug("Redis 幂等不可用，依赖唯一索引兜底 eventId={}", eventId);
            return true;
        }
    }

    private void release(String eventId) {
        if (isBlank(eventId)) {
            return;
        }
        try {
            redis.delete(EVT_IDEM_PREFIX + eventId);
        } catch (RuntimeException ignored) {
            // 忽略
        }
    }

    private static OffsetDateTime parseCapturedAt(String raw) {
        if (isBlank(raw)) {
            return null;
        }
        return OffsetDateTime.parse(raw.trim());
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}