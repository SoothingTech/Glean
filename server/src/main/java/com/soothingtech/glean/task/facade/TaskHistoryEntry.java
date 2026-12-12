package com.soothingtech.glean.task.facade;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 收件箱 7 天历史记录的只读门面条目（区分系统自动入程 AUTO 与人工已处理 HANDLED） */
public record TaskHistoryEntry(
        UUID taskId,
        String title,
        String type,
        String typeLabel,
        String currentStatus,
        String currentStatusLabel,
        String historyKind,
        String action,
        OffsetDateTime actionAt,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        UUID sourceMessageId,
        int version,
        boolean canReopen,
        boolean canRemoveFromPlan
) {
}
