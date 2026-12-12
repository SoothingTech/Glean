package com.soothingtech.glean.plan.facade;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

/**
 * 排程读侧门面（只读，供 view 模块做精确日程冲突预警与顺延时段推荐）。
 * 仅由 view 编排调用，task 模块不得依赖本接口。
 */
public interface PlanQueryFacade {

    /** 查询与 [start, end) 重叠的当前日程（排除 excludeTaskId 自身） */
    List<PlanConflictView> conflicts(UUID userId, OffsetDateTime start, OffsetDateTime end, UUID excludeTaskId);

    /** 基于现有忙时，在当天及相邻天工作时段（09:00–21:00）内推荐 1..maxSuggestions 个空闲替代时段 */
    List<SuggestedSlotView> suggestSlots(UUID userId,
                                         OffsetDateTime desiredStart,
                                         OffsetDateTime desiredEnd,
                                         UUID excludeTaskId,
                                         int maxSuggestions);

    /** 批量按 planId 查询同一用户的排程时间摘要 */
    default java.util.Map<UUID, PlanTimeView> byIds(UUID userId, java.util.Collection<UUID> planIds) {
        return java.util.Map.of();
    }

    /** 批量按 taskId 查询同一用户的当前生效排程时间摘要 */
    default java.util.Map<UUID, PlanTimeView> currentByTaskIds(UUID userId, java.util.Collection<UUID> taskIds) {
        return java.util.Map.of();
    }
}
