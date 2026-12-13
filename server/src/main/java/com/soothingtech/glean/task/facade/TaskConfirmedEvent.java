package com.soothingtech.glean.task.facade;

import java.util.UUID;

/**
 * 任务进入已确认（CONFIRMED）或已入程日程更新时间窗口后发布的领域事件。
 * 排程模块在事务提交后监听该事件，对具备明确时段的日程型任务立即在对应目标日期落块，无需手动点击重新排程。
 */
public record TaskConfirmedEvent(UUID userId, UUID taskId) {
}
