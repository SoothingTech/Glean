package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 任务修订记录（F09 溯源）：一次变更的前后快照与操作者。
 *
 * @param version 变更后的任务版本号（与 task.version 对齐）
 * @param action  CREATED / UPDATED / CONFIRMED / DONE / CANCELLED / UNDONE 等
 * @param before  变更前关键字段（可能为空 Map）
 * @param after   变更后关键字段
 * @param actor   操作者（用户设备标识或 system:* 系统动作）
 */
public record TaskRevisionView(
        UUID id,
        UUID taskId,
        int version,
        String action,
        Map<String, Object> before,
        Map<String, Object> after,
        String actor,
        OffsetDateTime createdAt
) {
}
