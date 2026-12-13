package com.soothingtech.glean.plan.app;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.plan.ai.ScheduleHabitSynthesizer;
import com.soothingtech.glean.plan.domain.Plan;
import com.soothingtech.glean.plan.domain.PlanRepository;
import com.soothingtech.glean.plan.domain.ScheduleFeedbackLog;
import com.soothingtech.glean.plan.domain.ScheduleFeedbackLogRepository;
import com.soothingtech.glean.task.facade.TaskLifecycleFeedbackEvent;
import com.soothingtech.glean.task.facade.TaskQueryFacade;
import com.soothingtech.glean.task.facade.TaskView;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/**
 * 排程隐性反馈采集服务：无感记录用户拖拽改期、边缘拉时长、快捷微调、退回收件箱与提前完成行为，
 * 并在撤销回退时清理误操作记录；累计达到阈值后在事务提交后异步触发语义层习惯提炼。
 */
@Service
public class ScheduleFeedbackService {

    private static final Logger log = LoggerFactory.getLogger(ScheduleFeedbackService.class);
    public static final String SOURCE_UNDO_REVERT = "UNDO_REVERT";
    private static final Duration UNDO_CLEANUP_WINDOW = Duration.ofMinutes(5);

    private final ScheduleFeedbackLogRepository feedbackRepository;
    private final PlanRepository planRepository;
    private final TaskQueryFacade taskQueryFacade;
    private final ObjectProvider<ScheduleHabitSynthesizer> synthesizerProvider;

    public ScheduleFeedbackService(ScheduleFeedbackLogRepository feedbackRepository,
                                   PlanRepository planRepository,
                                   TaskQueryFacade taskQueryFacade,
                                   ObjectProvider<ScheduleHabitSynthesizer> synthesizerProvider) {
        this.feedbackRepository = feedbackRepository;
        this.planRepository = planRepository;
        this.taskQueryFacade = taskQueryFacade;
        this.synthesizerProvider = synthesizerProvider;
    }

    /** 记录改期/拉伸时长反馈；绝不向外抛异常干扰主流程 */
    public void recordMoveQuietly(UUID userId,
                                  Plan beforePlan,
                                  Plan afterPlan,
                                  TaskView task,
                                  String feedbackSourceRaw) {
        try {
            if (userId == null || beforePlan == null || afterPlan == null) {
                return;
            }
            if (SOURCE_UNDO_REVERT.equalsIgnoreCase(feedbackSourceRaw == null ? "" : feedbackSourceRaw.trim())) {
                deleteRecentForTask(userId, afterPlan.getTaskId());
                return;
            }

            OffsetDateTime bStart = Times.of(beforePlan.getStartAt());
            OffsetDateTime bEnd = Times.of(beforePlan.getEndAt());
            OffsetDateTime aStart = Times.of(afterPlan.getStartAt());
            OffsetDateTime aEnd = Times.of(afterPlan.getEndAt());
            int beforeDur = (int) Math.max(1, Duration.between(bStart, bEnd).toMinutes());
            int afterDur = (int) Math.max(1, Duration.between(aStart, aEnd).toMinutes());

            String actionType = resolveMoveAction(feedbackSourceRaw, bStart, bEnd, aStart, aEnd, beforeDur, afterDur);
            OffsetDateTime deadline = task == null || task.deadline() == null ? null : Times.of(task.deadline());
            Integer leadMinutes = deadline == null
                    ? null
                    : clampLeadMinutes(Duration.between(aEnd, deadline).toMinutes());

            ScheduleFeedbackLog entry = new ScheduleFeedbackLog(
                    userId,
                    afterPlan.getTaskId(),
                    afterPlan.getId(),
                    actionType,
                    task == null ? null : task.type(),
                    task == null ? null : task.title(),
                    FreeSlotCalculator.resolvePlace(task),
                    bStart,
                    bEnd,
                    aStart,
                    aEnd,
                    beforeDur,
                    afterDur,
                    deadline,
                    leadMinutes,
                    beforePlan.getScheduleSource());
            feedbackRepository.save(entry);
            triggerSynthesisAfterCommit(userId);
        } catch (RuntimeException e) {
            log.warn("记录改期反馈失败（忽略不影响主流程）: {}", e.getMessage());
        }
    }

    /** 记录任务完成 / 退回收件箱 / 撤销事件反馈 */
    public void recordLifecycleEventQuietly(TaskLifecycleFeedbackEvent event) {
        try {
            if (event == null || event.userId() == null || event.taskId() == null) {
                return;
            }
            if (TaskLifecycleFeedbackEvent.ACTION_UNDO_REVERT.equals(event.actionType())) {
                deleteRecentForTask(event.userId(), event.taskId());
                return;
            }
            if (!TaskLifecycleFeedbackEvent.ACTION_TASK_DONE.equals(event.actionType())
                    && !TaskLifecycleFeedbackEvent.ACTION_REOPEN_INBOX.equals(event.actionType())) {
                return;
            }

            Optional<Plan> activePlan = planRepository.findByTaskIdAndSupersededByIsNull(event.taskId());
            TaskView taskView = taskQueryFacade.byId(event.userId(), event.taskId()).orElse(null);
            String place = event.placeText();
            if ((place == null || place.isBlank()) && taskView != null) {
                place = FreeSlotCalculator.resolvePlace(taskView);
            }

            OffsetDateTime beforeStart = activePlan.map(p -> Times.of(p.getStartAt())).orElse(null);
            OffsetDateTime beforeEnd = activePlan.map(p -> Times.of(p.getEndAt())).orElse(null);
            Integer beforeDur = (beforeStart != null && beforeEnd != null)
                    ? (int) Math.max(1, Duration.between(beforeStart, beforeEnd).toMinutes())
                    : null;
            OffsetDateTime occurredAt = event.occurredAt() == null
                    ? OffsetDateTime.now(Times.ZONE)
                    : Times.of(event.occurredAt());
            OffsetDateTime deadline = event.deadline() == null ? null : Times.of(event.deadline());
            Integer leadMinutes = null;
            if (TaskLifecycleFeedbackEvent.ACTION_TASK_DONE.equals(event.actionType()) && deadline != null) {
                leadMinutes = clampLeadMinutes(Duration.between(occurredAt, deadline).toMinutes());
            }

            // 若既无排程块也无截止时间（纯收件箱任务直接完成），不作为排程反馈噪音
            if (activePlan.isEmpty() && leadMinutes == null) {
                return;
            }

            ScheduleFeedbackLog entry = new ScheduleFeedbackLog(
                    event.userId(),
                    event.taskId(),
                    activePlan.map(Plan::getId).orElse(null),
                    event.actionType(),
                    event.taskType(),
                    event.taskTitle(),
                    place,
                    beforeStart,
                    beforeEnd,
                    null,
                    null,
                    beforeDur,
                    null,
                    deadline,
                    leadMinutes,
                    activePlan.map(Plan::getScheduleSource).orElse(null));
            feedbackRepository.save(entry);
            triggerSynthesisAfterCommit(event.userId());
        } catch (RuntimeException e) {
            log.warn("记录任务生命周期反馈失败（忽略不影响主流程）: {}", e.getMessage());
        }
    }

    private void deleteRecentForTask(UUID userId, UUID taskId) {
        if (taskId == null) {
            return;
        }
        OffsetDateTime cutoff = OffsetDateTime.now().minus(UNDO_CLEANUP_WINDOW);
        List<ScheduleFeedbackLog> recent = feedbackRepository
                .findByUserIdAndTaskIdAndCreatedAtAfterOrderByCreatedAtDesc(userId, taskId, cutoff);
        if (!recent.isEmpty()) {
            // 仅撤回最近一条 5 分钟内产生的反馈
            feedbackRepository.delete(recent.get(0));
        }
    }

    private void triggerSynthesisAfterCommit(UUID userId) {
        ScheduleHabitSynthesizer synthesizer = synthesizerProvider.getIfAvailable();
        if (synthesizer == null) {
            return;
        }
        Runnable fire = () -> synthesizer.maybeTriggerAsync(userId);
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    fire.run();
                }
            });
        } else {
            fire.run();
        }
    }

    private static String resolveMoveAction(String raw,
                                            OffsetDateTime bStart,
                                            OffsetDateTime bEnd,
                                            OffsetDateTime aStart,
                                            OffsetDateTime aEnd,
                                            int beforeDur,
                                            int afterDur) {
        if (raw != null && !raw.isBlank()) {
            String norm = raw.trim().toUpperCase();
            if (ScheduleFeedbackLog.ACTION_DRAG_MOVE.equals(norm)
                    || ScheduleFeedbackLog.ACTION_QUICK_NUDGE.equals(norm)
                    || ScheduleFeedbackLog.ACTION_RESIZE_DURATION.equals(norm)) {
                return norm;
            }
        }
        if (beforeDur != afterDur && (bStart.isEqual(aStart) || bEnd.isEqual(aEnd))) {
            return ScheduleFeedbackLog.ACTION_RESIZE_DURATION;
        }
        return ScheduleFeedbackLog.ACTION_DRAG_MOVE;
    }

    private static Integer clampLeadMinutes(long minutes) {
        long clamped = Math.max(-60L * 24 * 7, Math.min(60L * 24 * 30, minutes));
        return (int) clamped;
    }
}
