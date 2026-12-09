package com.soothingtech.glean.remind.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.remind.api.dto.ReminderView;
import com.soothingtech.glean.remind.domain.Reminder;
import com.soothingtech.glean.remind.domain.ReminderRepository;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.UUID;

/**
 * 提醒服务骨架（#46）：注册触发器 → 到点投递 → 回写结果。
 *
 * <p>延迟队列用 Redis ZSET（member=reminderId，score=触发时刻毫秒）。
 * 本片只记录投递结果，真实推送通道（WS 下发 / 厂商推送）留给后续切片；
 * 断线补发（#49）与抑制降级（#48）也未接入。
 */
@Service
public class ReminderService {

    private static final Logger log = LoggerFactory.getLogger(ReminderService.class);

    /** 延迟队列键；测试与运维排查需要引用，故公开 */
    public static final String ZSET_KEY = "glean:remind:zset";
    /** 提醒提前量：安排在开始前 10 分钟 */
    private static final Duration LEAD = Duration.ofMinutes(10);
    private static final int POLL_BATCH = 50;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");

    private final ReminderRepository repository;
    private final StringRedisTemplate redis;
    private final ConsentFacade consentFacade;

    public ReminderService(ReminderRepository repository,
                           StringRedisTemplate redis,
                           ConsentFacade consentFacade) {
        this.repository = repository;
        this.redis = redis;
        this.consentFacade = consentFacade;
    }

    /**
     * 方案生成/改期后注册触发器。
     *
     * <p><b>按 taskId 取消旧提醒</b>：改期会生成新的 planId，若只按 planId 取消，
     * 上一版方案的提醒会留在队列里，用户会收到两次提醒（实测于 #46 联调）。
     */
    @Transactional
    public Reminder register(UUID userId, UUID planId, UUID taskId, OffsetDateTime planStart) {
        repository.findByUserIdAndTaskIdOrderByTriggerAtAsc(userId, taskId).stream()
                .filter(r -> Reminder.STATE_ARMED.equals(r.getState()))
                .forEach(Reminder::cancel);

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime triggerAt = planStart.minus(LEAD);
        if (triggerAt.isBefore(now)) {
            // 方案就在眼前（或已过）：给 5 秒缓冲，便于演示与联调
            triggerAt = now.plusSeconds(5);
        }
        Reminder reminder = repository.save(new Reminder(userId, planId, taskId, triggerAt, "POLL"));
        redis.opsForZSet().add(ZSET_KEY, reminder.getId().toString(),
                (double) triggerAt.toInstant().toEpochMilli());
        return reminder;
    }

    /** 到点扫描：从 ZSET 取到期成员并投递（单实例语义；多实例需分布式锁） */
    @Scheduled(fixedDelay = 5000)
    @Transactional
    public void pollDue() {
        long nowMs = System.currentTimeMillis();
        Set<String> due;
        try {
            due = redis.opsForZSet().rangeByScore(ZSET_KEY, 0, nowMs, 0, POLL_BATCH);
        } catch (RuntimeException e) {
            log.warn("读取提醒队列失败: {}", e.getMessage());
            return;
        }
        if (due == null || due.isEmpty()) {
            return;
        }
        List<UUID> ids = new ArrayList<>();
        for (String raw : due) {
            try {
                ids.add(UUID.fromString(raw));
            } catch (IllegalArgumentException ignored) {
                redis.opsForZSet().remove(ZSET_KEY, raw);   // 脏成员直接清掉
            }
        }
        if (ids.isEmpty()) {
            return;
        }
        for (Reminder reminder : repository.findByIdIn(ids)) {
            reminder.markSent(Reminder.RESULT_DELIVERED);
            repository.save(reminder);
            redis.opsForZSet().remove(ZSET_KEY, reminder.getId().toString());
            log.debug("提醒已投递 reminderId={} taskId={}", reminder.getId(), reminder.getTaskId());
        }
    }

    @Transactional(readOnly = true)
    public List<ReminderView> list(UUID userId, UUID taskId, String fromRaw, String toRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        List<Reminder> reminders;
        if (taskId != null) {
            reminders = repository.findByUserIdAndTaskIdOrderByTriggerAtAsc(userId, taskId);
        } else {
            OffsetDateTime from = fromRaw == null || fromRaw.isBlank()
                    ? OffsetDateTime.now(ZONE).minusDays(1)
                    : parse(fromRaw, "from");
            OffsetDateTime to = toRaw == null || toRaw.isBlank()
                    ? from.plusDays(7)
                    : parse(toRaw, "to");
            if (!to.isAfter(from)) {
                throw new BizException(ErrorCodes.BAD_REQUEST, 400, "区间需满足 to > from");
            }
            reminders = repository.findByUserIdAndTriggerAtBetweenOrderByTriggerAtAsc(userId, from, to);
        }
        return reminders.stream().map(ReminderService::toView).toList();
    }

    /** 客户端确认已展示 / 完成 / 忽略；幂等 */
    @Transactional
    public ReminderView ack(UUID userId, UUID reminderId, String result) {
        Reminder reminder = repository.findById(reminderId)
                .filter(r -> r.getUserId().equals(userId))
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "提醒不存在或无权访问"));
        reminder.markAcked(result);
        repository.save(reminder);
        return toView(reminder);
    }

    private static ReminderView toView(Reminder reminder) {
        return new ReminderView(reminder.getId(), reminder.getPlanId(), reminder.getTaskId(),
                reminder.getTriggerAt(), reminder.getChannel(), reminder.getState(), reminder.getResult());
    }

    private static OffsetDateTime parse(String raw, String field) {
        try {
            return OffsetDateTime.parse(raw.trim());
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 需为 ISO-8601 时间");
        }
    }
}
