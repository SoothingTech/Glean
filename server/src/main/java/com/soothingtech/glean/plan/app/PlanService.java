package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.ingest.facade.MessageFragment;
import com.soothingtech.glean.ingest.facade.MessageQueryFacade;
import com.soothingtech.glean.plan.api.dto.PlanView;
import com.soothingtech.glean.plan.config.PlanProperties;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.remind.app.ReminderService;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskStatusFacade;
import com.soothingtech.glean.task.facade.TaskView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * 排程引擎骨架（#41）：贪心求解器把任务放进空闲时段，跑通「任务 → 方案 → 查询」链路。
 *
 * <p>设计文档的 CP-SAT（#42）与理由生成（#44）接入后只换实现，契约不变。
 *
 * <p><b>评审修正</b>：
 * <ul>
 *   <li>忙时集合排除「候选任务自己的当前方案」，否则每次重排都会把自己挤走（I1）</li>
 *   <li>所有对外时间与文案统一走 {@link Times}，避免同一方案出现 +08:00 与 Z 两副面孔（I2）</li>
 *   <li>无法排入时不保留陈旧方案（I4）</li>
 *   <li>当前方案取用时加行锁，避免并发重排撞部分唯一索引（B2）</li>
 *   <li>提醒注册失败只告警，不回滚排程（I5）</li>
 * </ul>
 */
@Service
public class PlanService {

    private static final Logger log = LoggerFactory.getLogger(PlanService.class);

    private static final String SOLVER_GREEDY = "GREEDY";
    private static final Duration BUFFER = Duration.ofMinutes(5);
    private static final LocalTime DAY_START = LocalTime.of(9, 0);
    private static final LocalTime DAY_END = LocalTime.of(21, 0);
    private static final int HORIZON_DAYS = 14;
    private static final int QUERY_LIMIT = 100;
    private static final int SNIPPET_MAX_CODEPOINTS = 160;
    private static final Duration MIN_DURATION = Duration.ofMinutes(5);
    private static final Duration MAX_DURATION = Duration.ofHours(4);
    private static final DateTimeFormatter HH_MM = DateTimeFormatter.ofPattern("HH:mm");

    private final PlanRepository planRepository;
    private final TaskQueryFacade taskQueryFacade;
    private final MessageQueryFacade messageQueryFacade;
    private final ConsentFacade consentFacade;
    private final ReminderService reminderService;
    /** #41 与任务状态的接缝：排程成功后把任务标为已排程 */
    private final TaskStatusFacade taskStatusFacade;
    private final PlanProperties planProperties;

    public PlanService(PlanRepository planRepository,
                       TaskQueryFacade taskQueryFacade,
                       MessageQueryFacade messageQueryFacade,
                       ConsentFacade consentFacade,
                       ReminderService reminderService,
                       TaskStatusFacade taskStatusFacade,
                       PlanProperties planProperties) {
        this.planRepository = planRepository;
        this.taskQueryFacade = taskQueryFacade;
        this.messageQueryFacade = messageQueryFacade;
        this.consentFacade = consentFacade;
        this.reminderService = reminderService;
        this.taskStatusFacade = taskStatusFacade;
        this.planProperties = planProperties;
    }

    /** 重排：把所有可排任务重新放一遍，旧方案标为被取代（不删除，保留历史） */
    @Transactional
    public List<PlanView> replan(UUID userId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);

        List<TaskView> candidates = new ArrayList<>();
        candidates.addAll(taskQueryFacade.query(userId, "CONFIRMED", QUERY_LIMIT));
        candidates.addAll(taskQueryFacade.query(userId, "SCHEDULED", QUERY_LIMIT));
        candidates.sort(Comparator
                .comparing(TaskView::deadline, Comparator.nullsLast(Comparator.naturalOrder()))
                .thenComparing(TaskView::createdAt, Comparator.nullsLast(Comparator.naturalOrder())));

        // 先清理终态任务留下的陈旧方案与提醒：任务完成/取消/过期后不该继续占着时段
        purgeStalePlans(userId);

        Set<UUID> candidateTaskIds = new HashSet<>();
        for (TaskView task : candidates) {
            candidateTaskIds.add(task.id());
        }

        // 忙时集合：只算「不属于本次候选任务」的当前方案。
        // 候选任务自己的旧方案不该挡自己的新位置（评审 I1：否则每次重排都会自挤一档）
        List<Interval> busy = new ArrayList<>();
        for (Plan existing : planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId)) {
            if (!candidateTaskIds.contains(existing.getTaskId())) {
                busy.add(new Interval(Times.of(existing.getStartAt()), Times.of(existing.getEndAt())));
            }
        }

        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).withSecond(0).withNano(0);
        OffsetDateTime horizonEnd = now.plusDays(HORIZON_DAYS);
        List<PlanView> result = new ArrayList<>();
        List<UUID> scheduledTaskIds = new ArrayList<>();

        for (TaskView task : candidates) {
            OffsetDateTime earliestRaw = task.windowStart() != null && task.windowStart().isAfter(now)
                    ? task.windowStart()
                    : now;
            OffsetDateTime latestRaw = task.windowEnd() != null ? task.windowEnd() : task.deadline();
            OffsetDateTime earliest = Times.of(earliestRaw);
            OffsetDateTime latest = Times.of(latestRaw);
            Duration duration = durationOf(task.type());

            OffsetDateTime start = place(earliest, latest, duration, busy, horizonEnd);
            Optional<Plan> current = planRepository.lockCurrentByTaskId(task.id());

            if (start == null) {
                // 评价 I4：排不进时不保留陈旧方案，否则接口说"没排上"、库里还躺着一条
                current.ifPresent(old -> {
                    planRepository.delete(old);
                    log.info("任务无法排入可用时段，移除旧方案 taskId={}", task.id());
                });
                continue;
            }
            OffsetDateTime end = start.plus(duration);

            Plan plan = new Plan(userId, task.id(), start, end, reason(task, start), SOLVER_GREEDY);
            current.ifPresent(old -> {
                old.supersede(plan.getId());
                planRepository.saveAndFlush(old);   // 先让旧行离开「当前」，再插新行
            });
            Plan saved = planRepository.saveAndFlush(plan);
            registerReminderQuietly(userId, saved, task);
            busy.add(new Interval(start, end));
            scheduledTaskIds.add(task.id());
            result.add(toView(saved, task));
        }

        // 排程成功 → 任务进入 SCHEDULED（失败只告警，不影响排程本身）
        if (!scheduledTaskIds.isEmpty()) {
            try {
                taskStatusFacade.markScheduled(userId, scheduledTaskIds);
            } catch (RuntimeException e) {
                log.warn("把任务标为已排程失败，排程结果保留: {}", e.getMessage());
            }
        }
        return result;
    }

    /** 终态任务不再需要安排：删掉其当前方案，并取消待发提醒 */
    private void purgeStalePlans(UUID userId) {
        for (Plan existing : planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId)) {
            Optional<TaskView> task = taskQueryFacade.byId(userId, existing.getTaskId());
            boolean terminal = task.isEmpty()
                    || "DONE".equals(task.get().status())
                    || "CANCELLED".equals(task.get().status())
                    || "EXPIRED".equals(task.get().status());
            if (!terminal) {
                continue;
            }
            planRepository.delete(existing);
            try {
                reminderService.cancelForTask(userId, existing.getTaskId());
            } catch (RuntimeException e) {
                log.warn("取消终态任务提醒失败 taskId={}: {}", existing.getTaskId(), e.getMessage());
            }
            log.info("清理终态任务的陈旧方案 taskId={} planId={}", existing.getTaskId(), existing.getId());
        }
    }

    @Transactional(readOnly = true)
    public List<PlanView> range(UUID userId, String fromRaw, String toRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        OffsetDateTime from = parse(fromRaw, "from");
        OffsetDateTime to = parse(toRaw, "to");
        if (!to.isAfter(from)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "区间需满足 to > from");
        }
        List<Plan> plans = planRepository
                .findByUserIdAndSupersededByIsNullAndStartAtLessThanAndEndAtGreaterThanOrderByStartAtAsc(
                        userId, to, from);
        if (plans.isEmpty()) {
            return List.of();
        }
        Set<UUID> taskIds = new HashSet<>();
        for (Plan plan : plans) {
            taskIds.add(plan.getTaskId());
        }
        Map<UUID, TaskView> taskMap = taskQueryFacade.byIds(userId, taskIds);
        Set<UUID> messageIds = new HashSet<>();
        for (TaskView task : taskMap.values()) {
            if (task.sourceMessageId() != null) {
                messageIds.add(task.sourceMessageId());
            }
        }
        Map<UUID, MessageFragment> fragmentMap = messageQueryFacade.byIds(userId, messageIds);
        List<PlanView> result = new ArrayList<>(plans.size());
        for (Plan plan : plans) {
            TaskView task = taskMap.get(plan.getTaskId());
            // 过滤掉已终态或已退回收件箱的任务，消除 TaskClosed 异步消费 5s 窗口内的幽灵日程
            if (task != null && !isActiveScheduled(task.status())) {
                continue;
            }
            MessageFragment fragment = task == null || task.sourceMessageId() == null
                    ? null
                    : fragmentMap.get(task.sourceMessageId());
            result.add(toView(plan, task, snippetOf(fragment)));
        }
        return result;
    }

    /**
     * 单条重新排程：仅为指定方案寻找下一个可用空闲时段，不打乱用户的其他日程。
     * 若当前位置之后已无空闲，则回退到约束区间内最早的空闲时段；完全无解抛 E3001 且保留原方案。
     */
    @Transactional
    public PlanView replanSingle(UUID userId, UUID planId) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        Plan current = planRepository.findByIdAndUserIdAndSupersededByIsNull(planId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_NOT_FOUND, 404, "方案不存在或已被取代"));
        TaskView task = taskQueryFacade.byId(userId, current.getTaskId())
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "任务不存在或无权访问"));
        if (!isActiveScheduled(task.status())) {
            throw new BizException(ErrorCodes.TASK_ILLEGAL_TRANSITION, 409, "当前任务状态不支持重新排程");
        }

        Plan locked = planRepository.lockCurrentByTaskId(task.id())
                .filter(p -> p.getId().equals(current.getId()))
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_NOT_FOUND, 404, "方案已被更新，请刷新后重试"));

        List<Plan> allCurrent = planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId);
        Set<UUID> otherTaskIds = new HashSet<>();
        for (Plan other : allCurrent) {
            if (!other.getTaskId().equals(task.id())) {
                otherTaskIds.add(other.getTaskId());
            }
        }
        Map<UUID, TaskView> otherTasks = taskQueryFacade.byIds(userId, otherTaskIds);
        List<Interval> busy = new ArrayList<>();
        for (Plan other : allCurrent) {
            if (other.getTaskId().equals(task.id())) {
                continue;
            }
            TaskView otherTask = otherTasks.get(other.getTaskId());
            if (otherTask != null && !isActiveScheduled(otherTask.status())) {
                continue;
            }
            busy.add(new Interval(Times.of(other.getStartAt()), Times.of(other.getEndAt())));
        }

        OffsetDateTime now = OffsetDateTime.now(Times.ZONE).withSecond(0).withNano(0);
        OffsetDateTime horizonEnd = now.plusDays(HORIZON_DAYS);
        OffsetDateTime earliestRaw = task.windowStart() != null && task.windowStart().isAfter(now)
                ? task.windowStart()
                : now;
        OffsetDateTime latestRaw = task.windowEnd() != null ? task.windowEnd() : task.deadline();
        OffsetDateTime earliest = Times.of(earliestRaw);
        OffsetDateTime latest = Times.of(latestRaw);

        Duration duration = Duration.between(Times.of(locked.getStartAt()), Times.of(locked.getEndAt()));
        if (duration.compareTo(MIN_DURATION) < 0 || duration.compareTo(MAX_DURATION) > 0) {
            duration = durationOf(task.type());
        }

        OffsetDateTime afterCurrent = Times.of(locked.getEndAt()).plus(BUFFER);
        OffsetDateTime preferredEarliest = afterCurrent.isAfter(earliest) ? afterCurrent : earliest;
        OffsetDateTime start = place(preferredEarliest, latest, duration, busy, horizonEnd);
        if (start == null) {
            start = place(earliest, latest, duration, busy, horizonEnd);
        }
        if (start == null) {
            throw new BizException(ErrorCodes.PLAN_NO_SOLUTION, 409, "排程无解：当前没有可用时段");
        }
        OffsetDateTime end = start.plus(duration);

        Plan next = new Plan(userId, task.id(), start, end,
                reason(task, start), SOLVER_GREEDY, locked.getVersion() + 1);
        locked.supersede(next.getId());
        planRepository.saveAndFlush(locked);
        Plan saved = planRepository.saveAndFlush(next);
        registerReminderQuietly(userId, saved, task);
        return toView(saved, task);
    }

    /**
     * 改期（#45）：把当前方案移到新时段，旧行标记被取代，版本号 +1。
     *
     * <p>校验（评审 I3）：不能改到过去、必须落在可配置的手动改期作息窗内（默认 06:00–23:30）、
     * 时长不超过 4 小时、且不能与同用户其它活跃方案重叠——否则「方案两两不重叠」这个不变量一次 move 就破了。
     */
    @Transactional
    public PlanView move(UUID userId, UUID planId, Integer expectedVersion,
                         String startRaw, String endRaw) {
        consentFacade.atLeast(userId, ConsentLevel.L1);
        OffsetDateTime start = parse(startRaw, "start");
        OffsetDateTime end = parse(endRaw, "end");
        if (!end.isAfter(start)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "结束时间必须晚于开始时间");
        }
        if (Duration.between(start, end).compareTo(MAX_DURATION) > 0) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "单次安排不能超过 4 小时");
        }
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        if (start.isBefore(now.minusMinutes(1))) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "不能把安排改到过去");
        }
        LocalTime manualStart = planProperties.getManualStart();
        LocalTime manualEnd = planProperties.getManualEnd();
        OffsetDateTime dayStart = start.toLocalDate().atTime(manualStart).atZone(Times.ZONE).toOffsetDateTime();
        OffsetDateTime dayEnd = start.toLocalDate().atTime(manualEnd).atZone(Times.ZONE).toOffsetDateTime();
        if (start.isBefore(dayStart) || end.isAfter(dayEnd)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                    "改期需在 " + HH_MM.format(manualStart) + "–" + HH_MM.format(manualEnd) + " 之间");
        }

        Plan current = planRepository.findByIdAndUserIdAndSupersededByIsNull(planId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_NOT_FOUND, 404, "方案不存在或已被取代"));
        if (expectedVersion != null && expectedVersion != current.getVersion()) {
            throw new BizException(ErrorCodes.VERSION_CONFLICT, 409,
                    "版本冲突：期望 " + expectedVersion + "，实际 " + current.getVersion());
        }

        List<Plan> allCurrent = planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId);
        Set<UUID> otherTaskIds = new HashSet<>();
        for (Plan other : allCurrent) {
            if (!other.getId().equals(current.getId()) && !other.getTaskId().equals(current.getTaskId())) {
                otherTaskIds.add(other.getTaskId());
            }
        }
        Map<UUID, TaskView> otherTasks = taskQueryFacade.byIds(userId, otherTaskIds);
        for (Plan other : allCurrent) {
            if (other.getId().equals(current.getId()) || other.getTaskId().equals(current.getTaskId())) {
                continue;
            }
            TaskView otherTask = otherTasks.get(other.getTaskId());
            if (otherTask != null && !isActiveScheduled(otherTask.status())) {
                continue;
            }
            OffsetDateTime otherStart = Times.of(other.getStartAt());
            OffsetDateTime otherEnd = Times.of(other.getEndAt());
            if (start.isBefore(otherEnd) && end.isAfter(otherStart)) {
                throw new BizException(ErrorCodes.PLAN_CONFLICT, 409,
                        "与新时段有冲突：该时段已被另一条安排占用");
            }
        }

        Plan next = new Plan(userId, current.getTaskId(), start, end,
                "因为手动改期，所以安排在 " + start.toLocalDate() + " "
                        + start.toLocalTime().toString().substring(0, 5) + " 处理",
                current.getSolver(), current.getVersion() + 1);
        current.supersede(next.getId());
        planRepository.saveAndFlush(current);
        Plan saved = planRepository.saveAndFlush(next);
        TaskView task = taskQueryFacade.byId(userId, saved.getTaskId()).orElse(null);
        if (task != null) {
            registerReminderQuietly(userId, saved, task);
        }
        return toView(saved, task);
    }

    private void registerReminderQuietly(UUID userId, Plan plan, TaskView task) {
        try {
            reminderService.register(userId, plan.getId(), plan.getTaskId(), plan.getStartAt());
        } catch (RuntimeException e) {
            // 提醒是增强能力，失败不能拖垮排程（评审 I5）
            log.warn("注册提醒失败，排程继续 planId={}: {}", plan.getId(), e.getMessage());
        }
    }

    private PlanView toView(Plan plan, TaskView task) {
        String snippet = null;
        if (task != null && task.sourceMessageId() != null) {
            snippet = snippetOf(messageQueryFacade.byId(task.sourceMessageId()).orElse(null));
        }
        return toView(plan, task, snippet);
    }

    private PlanView toView(Plan plan, TaskView task, String sourceSnippet) {
        return new PlanView(
                plan.getId(),
                plan.getTaskId(),
                task == null ? null : task.title(),
                Times.of(plan.getStartAt()),
                Times.of(plan.getEndAt()),
                plan.getReason(),
                plan.getSolver(),
                plan.getVersion(),
                task == null ? null : task.type(),
                task == null ? null : task.typeLabel(),
                task == null ? null : Times.of(task.deadline()),
                resolvePlace(task),
                task == null ? null : task.status(),
                task == null ? null : task.version(),
                sourceSnippet);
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

    private static boolean isActiveScheduled(String status) {
        return "CONFIRMED".equals(status) || "SCHEDULED".equals(status);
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

    /** 贪心：从最早时刻起找第一个不冲突、且落在作息窗口内的时段 */
    private OffsetDateTime place(OffsetDateTime earliest, OffsetDateTime latest, Duration duration,
                                 List<Interval> busy, OffsetDateTime horizonEnd) {
        OffsetDateTime candidate = align(earliest);
        for (int guard = 0; guard < 500; guard++) {
            if (candidate.isAfter(horizonEnd)) {
                return null;
            }
            OffsetDateTime end = candidate.plus(duration);
            if (latest != null && end.isAfter(latest)) {
                return null;
            }
            OffsetDateTime dayStart = candidate.toLocalDate().atTime(DAY_START).atZone(Times.ZONE).toOffsetDateTime();
            OffsetDateTime dayEnd = candidate.toLocalDate().atTime(DAY_END).atZone(Times.ZONE).toOffsetDateTime();
            if (candidate.isBefore(dayStart)) {
                candidate = dayStart;
                continue;
            }
            if (end.isAfter(dayEnd)) {
                candidate = dayStart.plusDays(1);
                continue;
            }
            Interval conflict = null;
            for (Interval interval : busy) {
                if (interval.overlaps(candidate, end)) {
                    conflict = interval;
                    break;
                }
            }
            if (conflict == null) {
                return candidate;
            }
            candidate = align(conflict.end().plus(BUFFER));
        }
        return null;
    }

    private static OffsetDateTime align(OffsetDateTime time) {
        int minute = time.getMinute();
        int add = (15 - minute % 15) % 15;
        return Times.of(time.plusMinutes(add).withSecond(0).withNano(0));
    }

    private static Duration durationOf(String typeCode) {
        if (typeCode == null) {
            return Duration.ofMinutes(15);
        }
        return switch (typeCode) {
            case "PAYMENT" -> Duration.ofMinutes(5);
            case "BOOKING" -> Duration.ofMinutes(30);
            case "APPOINTMENT" -> Duration.ofMinutes(60);
            default -> Duration.ofMinutes(10);   // PICKUP / RETURN / 未知
        };
    }

    /** 理由模板；#44 会换成由约束归因生成的「因为…所以…」 */
    private static String reason(TaskView task, OffsetDateTime start) {
        OffsetDateTime local = Times.of(start);
        String when = local.toLocalDate() + " " + local.toLocalTime().toString().substring(0, 5);
        if (task.deadline() != null) {
            return "因为截止时间是 " + Times.of(task.deadline()).toLocalDate() + "，所以安排在 " + when + " 处理";
        }
        return "因为这段时间空闲，所以安排在 " + when + " 处理";
    }

    private static OffsetDateTime parse(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 不能为空");
        }
        try {
            return Times.of(OffsetDateTime.parse(raw.trim()));
        } catch (RuntimeException e) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 需为 ISO-8601 时间");
        }
    }

    private record Interval(OffsetDateTime start, OffsetDateTime end) {
        boolean overlaps(OffsetDateTime otherStart, OffsetDateTime otherEnd) {
            return start.isBefore(otherEnd) && end.isAfter(otherStart);
        }
    }
}