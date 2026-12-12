package com.soothingtech.glean.task.facade;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** 任务中心读侧门面（只读，供 view 等模块使用） */
public interface TaskQueryFacade {

    Optional<TaskView> byId(UUID userId, UUID taskId);

    /** @param status TaskStatus 的 code，为空表示不筛选 */
    List<TaskView> query(UUID userId, String status, int limit);

    /** 批量按 ID 查询同一用户的任务只读视图，消除排程/提醒视图装配的 1+N */
    default java.util.Map<UUID, TaskView> byIds(UUID userId, java.util.Collection<UUID> taskIds) {
        if (userId == null || taskIds == null || taskIds.isEmpty()) {
            return java.util.Map.of();
        }
        java.util.Map<UUID, TaskView> out = new java.util.LinkedHashMap<>();
        for (UUID id : taskIds) {
            if (id != null && !out.containsKey(id)) {
                byId(userId, id).ifPresent(view -> out.put(id, view));
            }
        }
        return out;
    }

    /**
     * 收件箱历史记录查询（只读）。
     *
     * @param kind "AUTO"（仅系统自动入程）或 "HANDLED"（仅人工确认/忽略）
     * @param days 回溯天数（1..30，默认 7）
     */
    default List<TaskHistoryEntry> history(UUID userId, String kind, int days, int limit) {
        return List.of();
    }

    /** 批量查询主任务关联的合并消息 ID 列表（不含主任务自身 sourceMessageId） */
    default java.util.Map<UUID, List<UUID>> mergedMessageIds(java.util.Collection<UUID> taskIds) {
        return java.util.Map.of();
    }
}
