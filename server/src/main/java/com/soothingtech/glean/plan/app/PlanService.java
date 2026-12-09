package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.api.dto.PlanView;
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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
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
    private static final Duration MAX_DURATION = Duration.ofHours(4);

    private final PlanRepository planRepository;
    private final TaskQueryFacade taskQueryFacade;
    private final ConsentFacade consentFacade;
    private final ReminderService reminderService;
    /** #41 与任务状态的接缝：排程成功后把任务标为已排程 */
    private final TaskStatusFacade taskStatusFacade;

    public PlanService(PlanRepository planRepository,
                       TaskQueryFacade taskQueryFacade,
                       ConsentFacade consentFacade,
                       ReminderService reminderService,
                       TaskStatusFacade taskStatusFacade) {
        this.planRepository = planRepository;
        this.taskQueryFacade = taskQueryFacade;
        this.consentFacade = consentFacade;
        this.reminderService = reminderService;
        this.taskStatusFacade = taskStatusFacade;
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
            result.add(toView(saved, task.title()));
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
        return planRepository
                .findByUserIdAndSupersededByIsNullAndStartAtLessThanAndEndAtGreaterThanOrderByStartAtAsc(
                        userId, to, from)
                .stream()
                .map(plan -> toView(plan, taskQueryFacade.byId(userId, plan.getTaskId())
                        .map(TaskView::title).orElse(null)))
                .toList();
    }

    /**
     * 改期（#45）：把当前方案移到新时段，旧行标记被取代，版本号 +1。
     *
     * <p>校验（评审 I3）：不能改到过去、必须落在 09:00–21:00、时长不超过 4 小时、
     * 且不能与同用户其它当前方案重叠——否则「方案两两不重叠」这个不变量一次 move 就破了。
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
        OffsetDateTime dayStart = start.toLocalDate().atTime(DAY_START).atZone(Times.ZONE).toOffsetDateTime();
        OffsetDateTime dayEnd = start.toLocalDate().atTime(DAY_END).atZone(Times.ZONE).toOffsetDateTime();
        if (start.isBefore(dayStart) || end.isAfter(dayEnd)) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "改期需在 09:00–21:00 之间");
        }

        Plan current = planRepository.findByIdAndUserIdAndSupersededByIsNull(planId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.PLAN_NOT_FOUND, 404, "方案不存在或已被取代"));
        if (expectedVersion != null && expectedVersion != current.getVersion()) {
            throw new BizException(ErrorCodes.VERSION_CONFLICT, 409,
                    "版本冲突：期望 " + expectedVersion + "，实际 " + current.getVersion());
        }

        for (Plan other : planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId)) {
            if (other.getId().equals(current.getId()) || other.getTaskId().equals(current.getTaskId())) {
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
        taskQueryFacade.byId(userId, saved.getTaskId()).ifPresent(task -> registerReminderQuietly(userId, saved, task));

        String title = taskQueryFacade.byId(userId, saved.getTaskId()).map(TaskView::title).orElse(null);
        return toView(saved, title);
    }

    private void registerReminderQuietly(UUID userId, Plan plan, TaskView task) {
        try {
            reminderService.register(userId, plan.getId(), plan.getTaskId(), plan.getStartAt());
        } catch (RuntimeException e) {
            // 提醒是增强能力，失败不能拖垮排程（评审 I5）
            log.warn("注册提醒失败，排程继续 planId={}: {}", plan.getId(), e.getMessage());
        }
    }

    private PlanView toView(Plan plan, String title) {
        return new PlanView(plan.getId(), plan.getTaskId(), title,
                Times.of(plan.getStartAt()), Times.of(plan.getEndAt()),
                plan.getReason(), plan.getSolver(), plan.getVersion());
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