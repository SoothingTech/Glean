package com.soothingtech.glean.task.facade;

import java.time.OffsetDateTime;
import java.util.UUID;

/**
 * 任务写路径向排程模块发出的隐性行为反馈事件（如标记完成、退回收件箱、撤销），
 * 避免 task 模块反向依赖 plan 模块产生循环依赖。
 */
public record TaskLifecycleFeedbackEvent(
        UUID userId,
        UUID taskId,
        String actionType,
        String taskType,
        String taskTitle,
        String placeText,
        OffsetDateTime deadline,
        OffsetDateTime occurredAt
) {
    public static final String ACTION_TASK_DONE = "TASK_DONE";
    public static final String ACTION_REOPEN_INBOX = "REOPEN_INBOX";
    public static final String ACTION_UNDO_REVERT = "UNDO_REVERT";
}
