package com.soothingtech.glean.plan.event;

import com.soothingtech.glean.plan.config.TaskClosedProperties;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.remind.app.ReminderService;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 订阅 {@code TaskClosed}（5.4.2）：任务完成/取消后**立即**释放时段并注销提醒。
 *
 * <p>与排程里的「重排时对账」幂等并存：事件负责即时，对账负责兜底。
 *
 * <p>三条防呆（评审 2026-12）：
 * <ol>
 *   <li><b>eventId 去重</b>：消费组重建/回放时同一条事件可能再次到达，按 eventId SETNX 24h</li>
 *   <li><b>状态复核</b>：事件可能晚到（任务已 undo 回 CONFIRMED 并重新排程），
 *       删除前先查任务当前状态，非终态则跳过，避免误删新方案</li>
 *   <li><b>毒消息上限 + 死信</b>：同一记录处理失败超过上限就进死信并 ack，避免每 5 秒重试到天荒地老</li>
 * </ol>
 */
@Component
public class TaskClosedConsumer {

    private static final Logger log = LoggerFactory.getLogger(TaskClosedConsumer.class);

    private static final String GROUP_NAME = "glean-plan-task-closed";
    private static final String CONSUMER_NAME = TaskClosedConsumer.class.getSimpleName();
    private static final String EVENT_IDEM_PREFIX = "plan:evt:task_closed:";
    private static final Duration EVENT_IDEM_TTL = Duration.ofHours(24);
    private static final int READ_COUNT = 20;
    private static final int PENDING_SCAN_LIMIT = 100;

    private final StringRedisTemplate redis;
    private final PlanRepository planRepository;
    private final ReminderService reminderService;
    private final TaskQueryFacade taskQueryFacade;
    private final TaskClosedProperties properties;
    private final String streamKey;
    private final String deadLetterStream;
    private final String groupName;

    public TaskClosedConsumer(StringRedisTemplate redis,
                              PlanRepository planRepository,
                              ReminderService reminderService,
                              TaskQueryFacade taskQueryFacade,
                              TaskClosedProperties properties,
                              @Value("${glean.events.task-closed-key:glean:events:task_closed}")
                              String streamKey) {
        this.redis = redis;
        this.planRepository = planRepository;
        this.reminderService = reminderService;
        this.taskQueryFacade = taskQueryFacade;
        this.properties = properties;
        this.streamKey = streamKey;
        this.deadLetterStream = streamKey + ":dead";
        String suffix = properties.getGroupSuffix();
        this.groupName = suffix == null || suffix.isBlank() ? GROUP_NAME : GROUP_NAME + "-" + suffix.trim();
    }

    public String groupName() {
        return groupName;
    }

    public String streamKey() {
        return streamKey;
    }

    @PostConstruct
    public void ensureConsumerGroup() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            redis.opsForStream().createGroup(streamKey, ReadOffset.from("0-0"), groupName);
            log.info("TaskClosed 消费组已创建（从 0-0 起，历史事件由 '>' 依次投递） group={}", groupName);
        } catch (RuntimeException e) {
            String message = String.valueOf(e.getMessage());
            if (message.contains("BUSYGROUP")) {
                log.debug("TaskClosed 消费组已存在 group={}", groupName);
            } else {
                log.debug("初始化 TaskClosed 消费组状态: {}", message);
            }
        }
    }

    /** 处理一条 TaskClosed（幂等）：eventId 去重 + 状态复核后删方案、取消提醒 */
    public boolean handle(MapRecord<String, Object, Object> record) {
        String eventId = str(record.getValue().get("eventId"));
        if (eventId != null && !markProcessed(eventId)) {
            log.debug("TaskClosed 重复事件，跳过 eventId={}", eventId);
            return true;
        }
        Optional<UUID> taskId = uuid(record.getValue().get("taskId"));
        Optional<UUID> userId = uuid(record.getValue().get("userId"));
        if (taskId.isEmpty() || userId.isEmpty()) {
            log.warn("TaskClosed 载荷缺少 taskId/userId，跳过 recordId={}", record.getId());
            return false;
        }
        // 状态复核：事件可能晚到（任务已重新确认/排程），此时不能删新方案；
        // 若任务已终态或已撤回至收件箱（非 CONFIRMED/SCHEDULED），则释放时段并取消提醒。
        Optional<TaskView> task = taskQueryFacade.byId(userId.get(), taskId.get());
        if (task.isPresent() && isActiveScheduled(task.get().status())) {
            log.info("TaskClosed 晚到：任务当前状态 {}，跳过清理 taskId={}",
                    task.get().status(), taskId.get());
            return true;
        }
        planRepository.findByTaskIdAndSupersededByIsNull(taskId.get())
                .ifPresent(plan -> planRepository.delete(plan));
        reminderService.cancelForTask(userId.get(), taskId.get());
        log.info("TaskClosed 已释放时段 taskId={} status={}",
                taskId.get(), record.getValue().get("status"));
        return true;
    }

    private static boolean isActiveScheduled(String status) {
        return "CONFIRMED".equals(status) || "SCHEDULED".equals(status);
    }

    /** @return true 表示首次处理（可以继续）；false 表示重复事件 */
    private boolean markProcessed(String eventId) {
        try {
            Boolean first = redis.opsForValue()
                    .setIfAbsent(EVENT_IDEM_PREFIX + eventId, "1", EVENT_IDEM_TTL);
            return Boolean.TRUE.equals(first);
        } catch (RuntimeException e) {
            // Redis 异常时宁可重复处理（幂等）也不要漏处理
            log.warn("TaskClosed 去重标记失败，按首次处理: {}", e.getMessage());
            return true;
        }
    }

    @Scheduled(fixedDelay = 5000)
    public void pollStream() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            ensureGroupIfNeeded();
            reclaimStalePending();
            List<MapRecord<String, Object, Object>> records = readNew();
            if (records == null || records.isEmpty()) {
                return;
            }
            for (MapRecord<String, Object, Object> record : records) {
                try {
                    handle(record);
                    redis.opsForStream().acknowledge(streamKey, groupName, record.getId());
                } catch (RuntimeException e) {
                    log.warn("处理 TaskClosed 失败，留待重试 recordId={}", record.getId(), e);
                }
            }
        } catch (RuntimeException e) {
            log.warn("读取 TaskClosed 失败: {}", e.getMessage());
        }
    }

    /**
     * 每轮先确保消费组存在：流存在但组缺失（首次启动、组被删、Redis 重建）时就地建组并排空历史。
     *
     * <p>为什么不用异常识别：Spring 把 Redis 错误包成 {@code Error in execution}，
     * NOGROUP 藏在 cause 链里，字符串匹配很脆（自测踩过）。
     *
     * <p>注意：组建在 {@code 0-0} 后用 {@code >} 读取会依次投递历史事件；
     * 用显式 ID 读到的只是本消费者的 PEL，**不是**历史（自测踩过）。
     */
    private void ensureGroupIfNeeded() {
        try {
            if (!Boolean.TRUE.equals(redis.hasKey(streamKey))) {
                return;   // 流都还没有，自然没有事件
            }
            redis.opsForStream().createGroup(streamKey, ReadOffset.from("0-0"), groupName);
            log.info("TaskClosed 消费组已创建（从 0-0 起，历史由 '>' 依次投递） group={}", groupName);
        } catch (RuntimeException e) {
            // BUSYGROUP（已存在）是正常路径；其它异常下一轮再试
            log.debug("确保 TaskClosed 消费组: {}", e.getMessage());
        }
    }

    /** 读新消息；消费组不存在（NOGROUP）时就地重建并重试一次（评审：启动瞬间 Redis 不可用会永久静默） */
    private List<MapRecord<String, Object, Object>> readNew() {
        try {
            return readWith(ReadOffset.lastConsumed());
        } catch (RuntimeException e) {
            // Spring 会把 Redis 错误包成 "Error in execution"，NOGROUP 在 cause 链里（自测发现）
            if (!isNoGroup(e)) {
                throw e;
            }
            log.info("TaskClosed 消费组丢失，重建 group={}", groupName);
            try {
                redis.opsForStream().createGroup(streamKey, ReadOffset.from("0-0"), groupName);
            } catch (RuntimeException ignored) {
                log.debug("重建 TaskClosed 消费组失败: {}", ignored.getMessage());
            }
            // 组建在 0-0：'>' 会把「组丢失期间」写入的事件依次投递（XREADGROUP 传显式 ID 只读 PEL，不是历史）
            return readWith(ReadOffset.lastConsumed());
        }
    }

    /** 判定是否是「消费组/流不存在」：需要遍历 cause 链，Spring 外层只报 "Error in execution" */
    private static boolean isNoGroup(Throwable error) {
        Throwable current = error;
        for (int depth = 0; current != null && depth < 10; depth++) {
            if (String.valueOf(current.getMessage()).contains("NOGROUP")) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    private List<MapRecord<String, Object, Object>> readWith(ReadOffset offset) {
        return redis.opsForStream().read(
                Consumer.from(groupName, CONSUMER_NAME),
                StreamReadOptions.empty().count(READ_COUNT),
                StreamOffset.create(streamKey, offset));
    }

    /** 回收超时未 ack 的记录；超过投递上限进死信 */
    void reclaimStalePending() {
        try {
            org.springframework.data.redis.connection.stream.PendingMessages pending =
                    redis.opsForStream().pending(streamKey, groupName, Range.unbounded(), PENDING_SCAN_LIMIT);
            if (pending == null) {
                return;
            }
            for (PendingMessage message : pending) {
                long idleMillis = message.getElapsedTimeSinceLastDelivery().toMillis();
                if (idleMillis < properties.getClaimIdleMillis()) {
                    continue;   // 还没到空闲门槛，不必发 XCLAIM（评审：避免每 5s 100 次往返）
                }
                if (message.getTotalDeliveryCount() > properties.getMaxDeliveryAttempts()) {
                    deadLetter(message.getId());
                    continue;
                }
                try {
                    List<MapRecord<String, Object, Object>> records = redis.opsForStream().claim(
                            streamKey, groupName, CONSUMER_NAME,
                            Duration.ofMillis(properties.getClaimIdleMillis()), message.getId());
                    if (records == null || records.isEmpty()) {
                        continue;
                    }
                    for (MapRecord<String, Object, Object> record : records) {
                        handle(record);
                        redis.opsForStream().acknowledge(streamKey, groupName, record.getId());
                    }
                } catch (RuntimeException e) {
                    log.warn("回收 TaskClosed pending 失败 recordId={}", message.getId(), e);
                }
            }
        } catch (RuntimeException e) {
            log.debug("扫描 TaskClosed pending 失败: {}", e.getMessage());
        }
    }

    /** 毒消息：写死信并 ack，避免无限重试 */
    private void deadLetter(org.springframework.data.redis.connection.stream.RecordId recordId) {
        try {
            Map<String, String> dead = new LinkedHashMap<>();
            dead.put("originalId", recordId.getValue());
            dead.put("stream", streamKey);
            dead.put("group", groupName);
            dead.put("reason", "EXCEEDED_MAX_DELIVERY_ATTEMPTS");
            dead.put("at", java.time.OffsetDateTime.now().toString());
            redis.opsForStream().add(
                    org.springframework.data.redis.connection.stream.StreamRecords
                            .mapBacked(dead).withStreamKey(deadLetterStream));
            redis.opsForStream().acknowledge(streamKey, groupName, recordId);
            log.warn("TaskClosed 毒消息进入死信 recordId={}", recordId);
        } catch (RuntimeException e) {
            log.warn("写 TaskClosed 死信失败 recordId={}: {}", recordId, e.getMessage());
        }
    }

    private static String str(Object value) {
        return value == null ? null : String.valueOf(value);
    }

    private static Optional<UUID> uuid(Object value) {
        String raw = str(value);
        if (raw == null || raw.isBlank()) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(raw));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}