package com.soothingtech.glean.view.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 收件箱「历史记录」抽屉条目（GET /api/v1/views/inbox/history） */
public record InboxHistoryItemView(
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
        String sourceText,
        InboxSourceView source,
        int version,
        boolean canReopen,
        boolean canRemoveFromPlan
) {
}
