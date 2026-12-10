package com.soothingtech.glean.remind.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 提醒视图（5.7.3.6 GET /reminders）。 */
public record ReminderView(
        UUID id,
        UUID planId,
        UUID taskId,
        OffsetDateTime triggerAt,
        String channel,
        String state,
        String result
) {
}
