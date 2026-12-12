package com.soothingtech.glean.plan.facade;

import java.time.OffsetDateTime;

/** 冲突顺延的空闲替代时段建议（只读门面 DTO，供 view 投影使用） */
public record SuggestedSlotView(
        OffsetDateTime start,
        OffsetDateTime end,
        String label
) {
}
