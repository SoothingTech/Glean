package com.soothingtech.glean.remind.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 提醒视图（5.7.3.6 GET /reminders）。追加关联日程标题/时间/地点与原文摘要供提醒中心展示。 */
public record ReminderView(
        UUID id,
        UUID planId,
        UUID taskId,
        OffsetDateTime triggerAt,
        String channel,
        String state,
        String result,
        String taskTitle,
        String taskType,
        String taskTypeLabel,
        OffsetDateTime planStart,
        OffsetDateTime planEnd,
        String place,
        String sourceSnippet
) {
}
