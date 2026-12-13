package com.soothingtech.glean.plan.event;

import com.soothingtech.glean.plan.app.PlanService;
import com.soothingtech.glean.task.facade.TaskConfirmedEvent;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/**
 * 监听任务确认入程事件（{@link TaskConfirmedEvent}）：
 * 对已有明确时间窗口的日程型任务（{@code windowStart != null}），无论来自人工确认还是异步 AI 自动入程，
 * 都在同一事务内立即于目标日期生成 {@code plan} 排程块并推进状态至 {@code SCHEDULED}，保证入程与落块原子可见。
 */
@Component
public class TaskConfirmedListener {

    private static final Logger log = LoggerFactory.getLogger(TaskConfirmedListener.class);

    private final PlanService planService;

    public TaskConfirmedListener(PlanService planService) {
        this.planService = planService;
    }

    @EventListener
    public void onTaskConfirmed(TaskConfirmedEvent event) {
        if (event == null || event.userId() == null || event.taskId() == null) {
            return;
        }
        try {
            planService.scheduleConfirmedTask(event.userId(), event.taskId());
        } catch (RuntimeException e) {
            log.warn("确认入程后即时落块失败，保留 CONFIRMED 待重排兜底 userId={} taskId={}: {}",
                    event.userId(), event.taskId(), e.getMessage());
        }
    }
}
