package com.soothingtech.glean.plan.event;

import com.soothingtech.glean.plan.app.ScheduleFeedbackService;
import com.soothingtech.glean.task.facade.TaskLifecycleFeedbackEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;

/** 监听任务完成、退回收件箱与撤销事件，无感记录排程习惯反馈日志。 */
@Component
public class TaskLifecycleFeedbackListener {

    private final ScheduleFeedbackService feedbackService;

    public TaskLifecycleFeedbackListener(ScheduleFeedbackService feedbackService) {
        this.feedbackService = feedbackService;
    }

    @EventListener
    public void onTaskLifecycleFeedback(TaskLifecycleFeedbackEvent event) {
        feedbackService.recordLifecycleEventQuietly(event);
    }
}
