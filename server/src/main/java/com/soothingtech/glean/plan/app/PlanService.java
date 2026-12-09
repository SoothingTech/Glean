package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.account.facade.ConsentFacade;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.plan.api.dto.PlanView;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Duration;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 排程引擎骨架（#41）：先用贪心求解器把任务放进空闲时段，跑通「任务 → 方案 → 查询」链路。
 *
 * <p>设计文档的 CP-SAT 求解器（#42）与理由生成（#44）接入后，这里只换实现，
 * 契约（plan 表 + replan/query 接口 + 版本取代）保持不变。
 *
 * <p>求解预算：本实现是同步贪心，天然在毫秒级；CP-SAT 接入后才需要 1 秒预算与超时降级。
 */
@Service
public class PlanService {

    private static final Logger log = LoggerFactory.getLogger(PlanService.class);

    private static final String SOLVER_GREEDY = "GREEDY";
    private static final Duration BUFFER = Duration.ofMinutes(5);
    private static final LocalTime DAY_START = LocalTime.of(9, 0);
    private static final LocalTime DAY_END = LocalTime.of(21, 0);
    private static final ZoneId ZONE = ZoneId.of("Asia/Shanghai");
    private static final int HORIZON_DAYS = 14;
    private static final int QUERY_LIMIT = 100;

    private final PlanRepository planRepository;
    private final TaskQueryFacade taskQueryFacade;
    private final ConsentFacade consentFacade;
    private final com.soothingtech.glean.remind.app.ReminderService reminderService;

    public PlanService(PlanRepository planRepository,
                       TaskQueryFacade taskQueryFacade,
                       ConsentFacade consentFacade,
                       com.soothingtech.glean.remind.app.ReminderService reminderService) {
        this.planRepository = planRepository;
        this.taskQueryFacade = taskQueryFacade;
        this.consentFacade = consentFacade;
        this.reminderService = reminderService;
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

        List<Interval> busy = new ArrayList<>();
        for (Plan existing : planRepository.findByUserIdAndSupersededByIsNullOrderByStartAtAsc(userId)) {
            busy.add(new Interval(existing.getStartAt(), existing.getEndAt()));
        }

        OffsetDateTime now = OffsetDateTime.now().withSecond(0).withNano(0);
        OffsetDateTime horizonEnd = now.plusDays(HORIZON_DAYS);
        List<PlanView> result = new ArrayList<>();

        for (TaskView task : candidates) {
            OffsetDateTime earliest = task.windowStart() != null && task.windowStart().isAfter(now)
                    ? task.windowStart()
                    : now;
            OffsetDateTime latest = task.windowEnd() != null ? task.windowEnd() : task.deadline();
            Duration duration = durationOf(task.type());

            OffsetDateTime start = place(earliest, latest, duration, busy, horizonEnd);
            if (start == null) {
                log.debug("任务排不进可用时段 taskId={}", task.id());
                continue;
            }
            OffsetDateTime end = start.plus(duration);

            Plan plan = new Plan(userId, task.id(), start, end, reason(task, start), SOLVER_GREEDY);
            // 先标旧方案并 flush：部分唯一索引 uq_plan_task_current 要求同一任务
            // 任何时刻只有一条 superseded_by IS NULL，不能等 Hibernate 把 INSERT 排在 UPDATE 前
            planRepository.findByTaskIdAndSupersededByIsNull(task.id()).ifPresent(old -> {
                old.supersede(plan.getId());
                planRepository.saveAndFlush(old);
            });
            // 先 flush：reminder.plan_id 是立即校验的外键，方案行必须先落库
            Plan savedPlan = planRepository.saveAndFlush(plan);
            // 排程完成即注册提醒（#46）：改期会重新注册，旧触发器失效
            reminderService.register(userId, savedPlan.getId(), task.id(), start);
            busy.add(new Interval(start, end));
            result.add(toView(plan, task.title()));
        }
        return result;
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
     * <p>用 {@code If-Match} 版本号做乐观锁：不一致直接 409，不静默覆盖。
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

        Plan current = planRepository.findByIdAndUserIdAndSupersededByIsNull(planId, userId)
                .orElseThrow(() -> new BizException(ErrorCodes.TASK_NOT_FOUND, 404, "方案不存在或已被取代"));
        if (expectedVersion != null && expectedVersion != current.getVersion()) {
            throw new BizException(ErrorCodes.VERSION_CONFLICT, 409,
                    "版本冲突：期望 " + expectedVersion + "，实际 " + current.getVersion());
        }

        Plan next = new Plan(userId, current.getTaskId(), start, end,
                "因为手动改期，所以安排在 " + start.toLocalDate() + " "
                        + start.toLocalTime().toString().substring(0, 5) + " 处理",
                current.getSolver(), current.getVersion() + 1);
        current.supersede(next.getId());
        planRepository.saveAndFlush(current);   // 先让旧行离开「当前」，再插新行（外键延迟校验）
        Plan savedNext = planRepository.saveAndFlush(next);
        reminderService.register(userId, savedNext.getId(), savedNext.getTaskId(), start);

        String title = taskQueryFacade.byId(userId, next.getTaskId()).map(TaskView::title).orElse(null);
        return toView(next, title);
    }

    private PlanView toView(Plan plan, String title) {
        return new PlanView(plan.getId(), plan.getTaskId(), title,
                plan.getStartAt(), plan.getEndAt(), plan.getReason(), plan.getSolver(), plan.getVersion());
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
            OffsetDateTime dayStart = candidate.toLocalDate().atTime(DAY_START).atZone(ZONE).toOffsetDateTime();
            OffsetDateTime dayEnd = candidate.toLocalDate().atTime(DAY_END).atZone(ZONE).toOffsetDateTime();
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
        return time.plusMinutes(add).withSecond(0).withNano(0);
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
        String when = start.toLocalDate() + " " + start.toLocalTime().toString().substring(0, 5);
        if (task.deadline() != null) {
            return "因为截止时间是 " + task.deadline().toLocalDate() + "，所以安排在 " + when + " 处理";
        }
        return "因为这段时间空闲，所以安排在 " + when + " 处理";
    }

    private static OffsetDateTime parse(String raw, String field) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, field + " 不能为空");
        }
        try {
            return OffsetDateTime.parse(raw.trim());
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
