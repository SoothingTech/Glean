package com.soothingtech.glean.plan.event;

import com.soothingtech.glean.plan.config.TaskClosedProperties;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.remind.app.ReminderService;
import jakarta.annotation.PostConstruct;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 订阅 {@code TaskClosed}（5.4.2）：任务完成/取消/过期后**立即**释放时段并注销提醒。
 *
 * <p>为什么还要它：排程里的「重排时对账」只在用户主动重排时才清理；事件订阅让清理即时发生。
 * 两者幂等共存，事件晚到/丢失也不会留下永久残留。
 *
 * <p>消费骨架与 {@code MessageIngestedConsumer} 一致：消费组 + 定时读取 + 超时 pending 回收。
 */
@Component
public class TaskClosedConsumer {

    private static final Logger log = LoggerFactory.getLogger(TaskClosedConsumer.class);

    private static final String GROUP_NAME = "glean-plan-task-closed";
    private static final String CONSUMER_NAME = TaskClosedConsumer.class.getSimpleName();
    private static final int READ_COUNT = 20;
    private static final int PENDING_SCAN_LIMIT = 100;

    private final StringRedisTemplate redis;
    private final PlanRepository planRepository;
    private final ReminderService reminderService;
    private final TaskClosedProperties properties;
    private final String groupName;

    public TaskClosedConsumer(StringRedisTemplate redis,
                              PlanRepository planRepository,
                              ReminderService reminderService,
                              TaskClosedProperties properties) {
        this.redis = redis;
        this.planRepository = planRepository;
        this.reminderService = reminderService;
        this.properties = properties;
        String suffix = properties.getGroupSuffix();
        this.groupName = suffix == null || suffix.isBlank() ? GROUP_NAME : GROUP_NAME + "-" + suffix.trim();
    }

    public String groupName() {
        return groupName;
    }

    public String streamKey() {
        return properties.getStreamKey();
    }

    @PostConstruct
    public void ensureConsumerGroup() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            redis.opsForStream().createGroup(streamKey(), ReadOffset.from("0-0"), groupName);
        } catch (RuntimeException e) {
            log.debug("初始化 TaskClosed 消费组状态: {}", e.getMessage());
        }
    }

    /** 处理一条 TaskClosed：删当前方案 + 取消待发提醒（幂等） */
    public boolean handle(MapRecord<String, Object, Object> record) {
        Optional<UUID> taskId = uuid(record.getValue().get("taskId"));
        Optional<UUID> userId = uuid(record.getValue().get("userId"));
        if (taskId.isEmpty() || userId.isEmpty()) {
            log.warn("TaskClosed 载荷缺少 taskId/userId，跳过 recordId={}", record.getId());
            return false;
        }
        planRepository.findByTaskIdAndSupersededByIsNull(taskId.get())
                .ifPresent(plan -> planRepository.delete(plan));
        reminderService.cancelForTask(userId.get(), taskId.get());
        log.info("TaskClosed 已释放时段 taskId={} status={}",
                taskId.get(), record.getValue().get("status"));
        return true;
    }

    @Scheduled(fixedDelay = 5000)
    public void pollStream() {
        if (!properties.isEnabled()) {
            return;
        }
        try {
            reclaimStalePending();
            List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                    Consumer.from(groupName, CONSUMER_NAME),
                    StreamReadOptions.empty().count(READ_COUNT),
                    StreamOffset.create(streamKey(), ReadOffset.lastConsumed()));
            if (records == null || records.isEmpty()) {
                return;
            }
            for (MapRecord<String, Object, Object> record : records) {
                try {
                    handle(record);
                    redis.opsForStream().acknowledge(streamKey(), groupName, record.getId());
                } catch (RuntimeException e) {
                    log.warn("处理 TaskClosed 失败，留待重试 recordId={}", record.getId(), e);
                }
            }
        } catch (RuntimeException e) {
            log.warn("读取 TaskClosed 失败: {}", e.getMessage());
        }
    }

    /** 超时未 ack 的记录重新 claim 并处理 */
    void reclaimStalePending() {
        try {
            var pending = redis.opsForStream().pending(streamKey(), groupName, org.springframework.data.domain.Range.unbounded(),
                    PENDING_SCAN_LIMIT);
            if (pending == null || pending.isEmpty()) {
                return;
            }
            for (var message : pending) {
                RecordId claimed = null;
                try {
                    List<MapRecord<String, Object, Object>> records = redis.opsForStream().claim(
                            streamKey(), groupName, CONSUMER_NAME,
                            Duration.ofMillis(properties.getClaimIdleMillis()), message.getId());
                    if (records == null || records.isEmpty()) {
                        continue;
                    }
                    for (MapRecord<String, Object, Object> record : records) {
                        handle(record);
                        redis.opsForStream().acknowledge(streamKey(), groupName, record.getId());
                        claimed = record.getId();
                    }
                } catch (RuntimeException e) {
                    log.warn("回收 TaskClosed pending 失败 recordId={}", message.getId(), e);
                }
                if (claimed == null) {
                    log.debug("pending 尚未达到空闲门槛 recordId={}", message.getId());
                }
            }
        } catch (RuntimeException e) {
            log.debug("扫描 TaskClosed pending 失败: {}", e.getMessage());
        }
    }

    private static Optional<UUID> uuid(Object value) {
        if (value == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(UUID.fromString(String.valueOf(value)));
        } catch (IllegalArgumentException e) {
            return Optional.empty();
        }
    }
}
