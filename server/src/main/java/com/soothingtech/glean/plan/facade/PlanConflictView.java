package com.soothingtech.glean.plan.facade;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 与待办时段重叠的已有日程摘要（只读门面 DTO，供 view 投影使用） */
public record PlanConflictView(
        UUID planId,
        UUID taskId,
        String title,
        OffsetDateTime start,
        OffsetDateTime end
) {
}
