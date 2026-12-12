package com.soothingtech.glean.remind.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.plan.facade.PlanQueryFacade;
import com.soothingtech.glean.plan.facade.PlanTimeView;
import com.soothingtech.glean.remind.api.dto.ReminderView;
import com.soothingtech.glean.remind.domain.Reminder;
import com.soothingtech.glean.remind.config.RemindSuppressProperties;
import com.soothingtech.glean.remind.domain.ReminderRepository;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 提醒服务骨架（#46）：注册触发器 → 到点投递 → 回写结果。
 *
 * <p>延迟队列用 Redis ZSET（member=reminderId，score=触发时刻毫秒）。
 *
 * <p><b>队列自愈</b>（评审 B1）：ZSET 只增不减会让孤儿成员占满每批 50 个名额，
 * 到点提醒永远投不出去。因此：
 * <ul>
 *   <li>每轮把「取到但库里没有 / 已非 ARMED」的成员一律 ZREM</li>
 *   <li>取消旧提醒时同步 ZREM</li>
 *   <li>{@link #reconcile()} 定期把「ARMED 且已到点但不在队列」的行补回队列</li>
 * </ul>
 *
 * <p><b>失败降级</b>（评审 I5）：Redis 异常只记日志、不抛给调用方——
 * 排程不能因为提醒注册失败而回滚。真实投递通道（WS / 厂商推送）留给后续切片。
 */
@Service
public class ReminderService {

    private static final Logger log = LoggerFactory.getLogger(ReminderService.class);

    /** 延迟队列键；测试与运维排查需要引用，故公开 */
    public static final String ZSET_KEY = "glean:remind:zset";
    /** 提醒提前量：安排在开始前 10 分钟 */
    private static final Duration LEAD = Duration.ofMinutes(10);
    private static final int POLL_BATCH = 50;
    private static final int SNIPPET_MAX_CODEPOINTS = 160;
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    /** 允许的确认结果，避免脏值落库（评审 S3） */
    private static final Set<String> ALLOWED_RESULTS = Set.of(
            Reminder.RESULT_ACKED, Reminder.RESULT_IGNORED, Reminder.RESULT_DELIVERED);

    private final ReminderRepository repository;
    private final StringRedisTemplate redis;
    private final ConsentFacade consentFacade;
    private final TaskQueryFacade taskQueryFacade;
    private final PlanQueryFacade planQueryFacade;
    private final MessageQueryFacade messageQueryFacade;
    /** #48：免打扰 / 每日上限 / 去重 */
    private final RemindSuppressProperties suppressProperties;
    /** ReminderFired 事件（5.4.2）：投递/抑制后通知下游（推送、审计、视图） */
    private final String firedStreamKey;
    private final long firedMaxLen;
    /** 后台投递/对账开关：测试与演练可关，避免向共享 Redis 真投递 */
    private final boolean schedulerEnabled;

    public ReminderService(ReminderRepository repository,
                           StringRedisTemplate redis,
                           ConsentFacade consentFacade,
                           TaskQueryFacade taskQueryFacade,
                           PlanQueryFacade planQueryFacade,
                           MessageQueryFacade messageQueryFacade,
                           RemindSuppressProperties suppressProperties,
                           @org.springframework.beans.factory.annotation.Value(
                                   "${glean.events.reminder-fired-key:glean:events:reminder_fired}")
                           String firedStreamKey,
                           @org.springframework.beans.factory.annotation.Value(
                                   "${glean.events.stream-maxlen:100000}")
                           long firedMaxLen,
                           @org.springframework.beans.factory.annotation.Value(
                                   "${glean.remind.scheduler-enabled:true}")
                           boolean schedulerEnabled) {
        this.repository = repository;
        this.redis = redis;
        this.consentFacade = consentFacade;
        this.taskQueryFacade = taskQueryFacade;
        this.planQueryFacade = planQueryFacade;
        this.messageQueryFacade = messageQueryFacade;
        this.suppressProperties = suppressProperties;
        this.firedStreamKey = firedStreamKey;
        this.firedMaxLen = firedMaxLen;
        this.schedulerEnabled = schedulerEnabled;
    }

    /**
     * 方案生成/改期后注册触发器。
     *
     * <p><b>按 taskId 取消旧提醒</b>：改期会生成新的 planId，若只按 planId 取消，
     * 上一版方案的提醒会留在队列里，用户会收到两次提醒（实测于 #46 联调）。
     *
     * <p>Redis 写失败不影响排程：只记 warn。
     */
    @Transactional
    public Reminder register(UUID userId, UUID planId, UUID taskId, OffsetDateTime planStart) {
        List<Reminder> old = repository.findByUserIdAndTaskIdOrderByTriggerAtAsc(userId, taskId);
        for (Reminder reminder : old) {
            if (Reminder.STATE_ARMED.equals(reminder.getState())) {
                reminder.cancel();
                repository.save(reminder);
                removeFromQueue(reminder.getId().toString());
            }
        }

        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime triggerAt = planStart.minus(LEAD);
        if (triggerAt.isBefore(now)) {
            // 方案就在眼前（或已过）：给 5 秒缓冲，便于演示与联调
            triggerAt = now.plusSeconds(5);
        }
        Reminder reminder = repository.save(new Reminder(userId, planId, taskId, triggerAt, "POLL"));
        enqueue(reminder.getId(), triggerAt);
        return reminder;
    }

    /**
     * 取消某任务所有待发提醒（任务完成/取消/过期时调用）。
     *
     * @return 取消的条数
     */
    @Transactional
    public int cancelForTask(UUID userId, UUID taskId) {
        int cancelled = 0;
        for (Reminder reminder : repository.findByUserIdAndTaskIdOrderByTriggerAtAsc(userId, taskId)) {
            if (Reminder.STATE_ARMED.equals(reminder.getState())) {
                reminder.cancel();
                repository.save(reminder);
                removeFromQueue(reminder.getId().toString());
                cancelled++;
            }
        }
        return cancelled;
    }

    /**
     * 到点扫描：取到期成员 → 投递 → 出队。
     *
     * <p>取到的成员**一定会出队**：行不存在（被级联删除）、已非 ARMED（被取消）、
     * 或已投递，都不能留在队列里挡住后面的成员。
     */
    /**
     * 定时入口：开关关闭时直接返回（测试/演练用）。
     * 真正的逻辑在 {@link #pollDue()}，用例可以直接调用它，不受开关影响。
     */
    @Scheduled(fixedDelay = 5000)
    @Transactional
    public void scheduledPollDue() {
        if (schedulerEnabled) {
            pollDue();
        }
    }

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
            } catch (IllegalArgumentException e) {
                removeFromQueue(raw);   // 脏成员直接清掉
            }
        }
        if (ids.isEmpty()) {
            return;
        }

        Set<UUID> known = new java.util.HashSet<>();
        for (Reminder reminder : repository.findByIdIn(ids)) {
            known.add(reminder.getId());
            if (Reminder.STATE_ARMED.equals(reminder.getState())) {
                String suppressReason = suppressReason(reminder, OffsetDateTime.now());
                if (suppressReason == null) {
                    reminder.markSent(Reminder.RESULT_DELIVERED);
                    log.debug("提醒已投递 reminderId={} taskId={}", reminder.getId(), reminder.getTaskId());
                } else {
                    // 被抑制：不发通知，只留记录（日历仍能看到），便于统计忽略率
                    reminder.markSent(Reminder.RESULT_SUPPRESSED);
                    log.info("提醒被抑制 reminderId={} taskId={} reason={}",
                            reminder.getId(), reminder.getTaskId(), suppressReason);
                }
                repository.save(reminder);
                // 事件在保存后发：下游看到的一定是已落库的状态；发送失败只告警
                publishFired(reminder);
            }
        }
        // 无论是已投递、已取消，还是行已不存在（级联删除），都出队
        for (UUID id : ids) {
            removeFromQueue(id.toString());
        }
        if (known.size() < ids.size()) {
            log.debug("清理孤儿提醒队列成员 {} 个", ids.size() - known.size());
        }
    }

    /**
     * 发布 {@code ReminderFired}（5.4.2）：载荷含渠道与结果，
     * 下游据此区分「已投递」与「被抑制」——抑制也要留痕，否则统计忽略率就是错的。
     *
     * <p>失败只告警：事件是通知侧的事，不能让提醒主流程失败。
     */
    private void publishFired(Reminder reminder) {
        try {
            java.util.Map<String, String> payload = new java.util.LinkedHashMap<>();
            payload.put("eventId", UUID.randomUUID().toString());
            payload.put("eventType", "ReminderFired");
            payload.put("reminderId", reminder.getId().toString());
            payload.put("taskId", reminder.getTaskId() == null ? "" : reminder.getTaskId().toString());
            payload.put("userId", reminder.getUserId().toString());
            payload.put("channel", reminder.getChannel() == null ? "" : reminder.getChannel());
            payload.put("result", reminder.getResult() == null ? "" : reminder.getResult());
            payload.put("firedAt", java.time.OffsetDateTime.now().toString());
            redis.opsForStream().add(
                    org.springframework.data.redis.connection.stream.StreamRecords
                            .mapBacked(payload).withStreamKey(firedStreamKey));
            if (firedMaxLen > 0) {
                try {
                    redis.opsForStream().trim(firedStreamKey, firedMaxLen, true);
                } catch (RuntimeException trimError) {
                    log.debug("ReminderFired 流裁剪失败（不影响发送）: {}", trimError.getMessage());
                }
            }
        } catch (RuntimeException e) {
            log.warn("发布 ReminderFired 失败 reminderId={}: {}", reminder.getId(), e.getMessage());
        }
    }

    /**
     * 对账：把「ARMED 且已到点、但不在队列里」的行补回队列。
     *
     * <p>覆盖两类丢失：注册时 Redis 写失败、以及队列被外部清空（运维/演练）。
     */
    /** 定时入口（对账）：开关关闭时直接返回 */
    @Scheduled(fixedDelay = 30_000)
    @Transactional(readOnly = true)
    public void scheduledReconcile() {
        if (schedulerEnabled) {
            reconcile();
        }
    }

    @Transactional(readOnly = true)
    public void reconcile() {
        try {
            OffsetDateTime horizon = OffsetDateTime.now().plusMinutes(1);
            List<Reminder> candidates = repository.findByTriggerAtLessThanEqualAndState(horizon, Reminder.STATE_ARMED);
            for (Reminder reminder : candidates) {
                Double score = redis.opsForZSet().score(ZSET_KEY, reminder.getId().toString());
                if (score == null) {
                    redis.opsForZSet().add(ZSET_KEY, reminder.getId().toString(),
                            (double) reminder.getTriggerAt().toInstant().toEpochMilli());
                    log.info("对账补回提醒 reminderId={}", reminder.getId());
                }
            }
        } catch (RuntimeException e) {
            log.warn("提醒对账失败: {}", e.getMessage());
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
        return toViews(userId, reminders);
    }

    /**
     * 断线补发（#49）：返回「已投递但还没 ack」的提醒。
     *
     * <p>客户端重连后拉这个清单，把离线期间错过的提醒补展示出来；
     * 被抑制（SUPPRESSED）的提醒不进清单——它们本来就不该打扰用户。
     *
     * @param sinceRaw 可选，ISO-8601；默认取最近 7 天
     */
    @Transactional(readOnly = true)
    public List<ReminderView> pending(UUID userId, String sinceRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        OffsetDateTime since = sinceRaw == null || sinceRaw.isBlank()
                ? OffsetDateTime.now(ZONE).minusDays(7)
                : parse(sinceRaw, "since");
        List<Reminder> rows = repository
                .findByUserIdAndStateAndResultAndTriggerAtAfterOrderByTriggerAtAsc(
                        userId, Reminder.STATE_SENT, Reminder.RESULT_DELIVERED, since);
        return toViews(userId, rows);
    }

    /** 全部已读：将当前用户最近 7 天（或 since 之后）所有已送达待确认提醒批量标为 ACKED */
    @Transactional
    public int ackAllPending(UUID userId, String sinceRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        OffsetDateTime since = sinceRaw == null || sinceRaw.isBlank()
                ? OffsetDateTime.now(ZONE).minusDays(7)
                : parse(sinceRaw, "since");
        List<Reminder> rows = repository
                .findByUserIdAndStateAndResultAndTriggerAtAfterOrderByTriggerAtAsc(
                        userId, Reminder.STATE_SENT, Reminder.RESULT_DELIVERED, since);
        if (rows.isEmpty()) {
            return 0;
        }
        for (Reminder reminder : rows) {
            reminder.markAcked(Reminder.RESULT_ACKED);
        }
        repository.saveAll(rows);
        return rows.size();
    }

    /** 客户端确认已展示 / 忽略；幂等，且拒绝脏结果值与已取消的提醒 */
    @Transactional
    public ReminderView ack(UUID userId, UUID reminderId, String result) {
        // 提醒含任务标题与时间：与 list/pending 一致，读/写都要过 L1 门禁
        consentFacade.atLeast(userId, ConsentLevel.L1);
        if (result != null && !result.isBlank() && !ALLOWED_RESULTS.contains(result)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                    "不支持的确认结果：" + result + "（可选 " + ALLOWED_RESULTS + "）");
        }
        Reminder reminder = repository.findById(reminderId)
                .filter(r -> r.getUserId().equals(userId))
                .orElseThrow(() -> new BizException(ErrorCodes.REMINDER_NOT_FOUND, 404, "提醒不存在或无权访问"));
        if (Reminder.STATE_CANCELLED.equals(reminder.getState())) {
            throw new BizException(ErrorCodes.REMINDER_ALREADY_CANCELLED, 409, "提醒已取消，不能再确认");
        }
        reminder.markAcked(result);
        repository.save(reminder);
        return toView(userId, reminder);
    }

    /**
     * 延期（5.7.3.6 /api/v1/reminders/{id}/snooze）：把当前提醒取消，按新时刻重新注册一条。
     *
     * <p>保留原 plan/task 归属；新提醒是独立行，旧行留 `CANCELLED` 便于审计。
     * `snoozeUntil` 必须是将来时刻（客户端传绝对时间）。
     */
    @Transactional
    public ReminderView snooze(UUID userId, UUID reminderId, String snoozeUntilRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        OffsetDateTime snoozeUntil = parse(snoozeUntilRaw, "snoozeUntil");
        if (!snoozeUntil.isAfter(OffsetDateTime.now())) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "snoozeUntil 必须是将来时刻");
        }
        Reminder current = repository.findById(reminderId)
                .filter(r -> r.getUserId().equals(userId))
                .orElseThrow(() -> new BizException(ErrorCodes.REMINDER_NOT_FOUND, 404, "提醒不存在或无权访问"));
        if (Reminder.STATE_CANCELLED.equals(current.getState())) {
            throw new BizException(ErrorCodes.REMINDER_ALREADY_CANCELLED, 409, "提醒已取消，不能再延期");
        }

        current.cancel();
        repository.save(current);
        removeFromQueue(current.getId().toString());

        Reminder next = repository.save(new Reminder(userId, current.getPlanId(), current.getTaskId(),
                snoozeUntil, current.getChannel()));
        enqueue(next.getId(), snoozeUntil);
        return toView(userId, next);
    }

    /**
     * 抑制判定（#48）：返回抑制原因，null 表示可以正常投递。
     *
     * <ol>
     *   <li>免打扰时段：只做日历标记，不发通知</li>
     *   <li>每任务每日投递上限</li>
     *   <li>同一任务短时间去重</li>
     * </ol>
     */
    private String suppressReason(Reminder reminder, OffsetDateTime now) {
        LocalTime localTime = now.atZoneSameInstant(ZONE).toLocalTime();
        if (inQuietHours(localTime)) {
            return "QUIET_HOURS";
        }
        OffsetDateTime dayStart = now.atZoneSameInstant(ZONE).toLocalDate()
                .atStartOfDay(ZONE).toOffsetDateTime();
        OffsetDateTime dayEnd = dayStart.plusDays(1);
        List<Reminder> deliveredToday = repository
                .findByTaskIdAndStateAndResultAndTriggerAtBetweenOrderByTriggerAtDesc(
                        reminder.getTaskId(), Reminder.STATE_SENT, Reminder.RESULT_DELIVERED, dayStart, dayEnd);
        if (deliveredToday.size() >= suppressProperties.getMaxPerTaskPerDay()) {
            return "DAILY_CAP";
        }
        OffsetDateTime dedupeFrom = now.minusMinutes(suppressProperties.getDedupeMinutes());
        boolean recentlyDelivered = deliveredToday.stream()
                .anyMatch(r -> r.getTriggerAt().isAfter(dedupeFrom));
        if (recentlyDelivered) {
            return "DEDUPE";
        }
        return null;
    }

    /** 免打扰时段判定；支持跨零点（如 23:00–07:00） */
    private boolean inQuietHours(LocalTime localTime) {
        LocalTime start = suppressProperties.getQuietStart();
        LocalTime end = suppressProperties.getQuietEnd();
        if (start == null || end == null || start.equals(end)) {
            return false;   // 起止相同表示关闭免打扰
        }
        if (start.isBefore(end)) {
            return !localTime.isBefore(start) && localTime.isBefore(end);
        }
        // 跨零点
        return !localTime.isBefore(start) || localTime.isBefore(end);
    }

    private void enqueue(UUID reminderId, OffsetDateTime triggerAt) {
        try {
            redis.opsForZSet().add(ZSET_KEY, reminderId.toString(),
                    (double) triggerAt.toInstant().toEpochMilli());
        } catch (RuntimeException e) {
            // 排程不能因为提醒写队列失败而回滚；对账任务会补回
            log.warn("提醒入队失败，等待对账补回 reminderId={}: {}", reminderId, e.getMessage());
        }
    }

    private void removeFromQueue(String member) {
        try {
            redis.opsForZSet().remove(ZSET_KEY, member);
        } catch (RuntimeException e) {
            log.warn("提醒出队失败 member={}: {}", member, e.getMessage());
        }
    }

    private ReminderView toView(UUID userId, Reminder reminder) {
        return toViews(userId, List.of(reminder)).get(0);
    }

    /** 批量装配提醒视图：通过三大只读门面一次性补齐任务标题、排程起止时间、地点与原文摘要，避免 1+N */
    private List<ReminderView> toViews(UUID userId, List<Reminder> reminders) {
        if (reminders.isEmpty()) {
            return List.of();
        }
        Set<UUID> taskIds = new LinkedHashSet<>();
        Set<UUID> planIds = new LinkedHashSet<>();
        for (Reminder r : reminders) {
            if (r.getTaskId() != null) {
                taskIds.add(r.getTaskId());
            }
            if (r.getPlanId() != null) {
                planIds.add(r.getPlanId());
            }
        }
        Map<UUID, TaskView> taskMap = taskQueryFacade.byIds(userId, taskIds);
        Map<UUID, PlanTimeView> planById = planQueryFacade.byIds(userId, planIds);
        Map<UUID, PlanTimeView> currentPlanByTask = planQueryFacade.currentByTaskIds(userId, taskIds);

        Set<UUID> messageIds = new LinkedHashSet<>();
        for (TaskView task : taskMap.values()) {
            if (task.sourceMessageId() != null) {
                messageIds.add(task.sourceMessageId());
            }
        }
        Map<UUID, MessageFragment> fragmentMap = messageQueryFacade.byIds(userId, messageIds);

        List<ReminderView> result = new ArrayList<>(reminders.size());
        for (Reminder r : reminders) {
            TaskView task = r.getTaskId() == null ? null : taskMap.get(r.getTaskId());
            PlanTimeView plan = r.getTaskId() == null ? null : currentPlanByTask.get(r.getTaskId());
            if (plan == null && r.getPlanId() != null) {
                plan = planById.get(r.getPlanId());
            }
            MessageFragment fragment = task == null || task.sourceMessageId() == null
                    ? null
                    : fragmentMap.get(task.sourceMessageId());
            result.add(new ReminderView(
                    r.getId(),
                    r.getPlanId(),
                    r.getTaskId(),
                    Times.of(r.getTriggerAt()),
                    r.getChannel(),
                    r.getState(),
                    r.getResult(),
                    task == null ? null : task.title(),
                    task == null ? null : task.type(),
                    task == null ? null : task.typeLabel(),
                    plan == null ? null : plan.start(),
                    plan == null ? null : plan.end(),
                    resolvePlace(task),
                    snippetOf(fragment)));
        }
        return result;
    }

    private static String resolvePlace(TaskView task) {
        if (task == null) {
            return null;
        }
        if (task.placeText() != null && !task.placeText().isBlank()) {
            return task.placeText().trim();
        }
        if (task.placeName() != null && !task.placeName().isBlank()) {
            return task.placeName().trim();
        }
        if (task.evidence() != null) {
            Object placeObj = task.evidence().get("place");
            if (placeObj instanceof Map<?, ?> placeMap) {
                Object text = placeMap.get("text");
                if (text != null && !String.valueOf(text).isBlank()) {
                    return String.valueOf(text).trim();
                }
            }
        }
        return null;
    }

    private static String snippetOf(MessageFragment fragment) {
        if (fragment == null || fragment.text() == null) {
            return null;
        }
        String trimmed = fragment.text().trim();
        if (trimmed.isEmpty()) {
            return null;
        }
        int cpCount = trimmed.codePointCount(0, trimmed.length());
        if (cpCount <= SNIPPET_MAX_CODEPOINTS) {
            return trimmed;
        }
        int endOffset = trimmed.offsetByCodePoints(0, SNIPPET_MAX_CODEPOINTS);
        return trimmed.substring(0, endOffset);
    }

    private static OffsetDateTime parse(String raw, String field) {
        try {
            return Times.of(OffsetDateTime.parse(raw.trim()));
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 需为 ISO-8601 时间");
        }
    }
}