package com.soothingtech.glean.task.api.dto;

import java.util.UUID;

/**
 * 单条手动触发 AI 优化的响应（POST /api/v1/tasks/{id}/ai-optimize）。
 */
public record TaskOptimizeActionView(
        UUID taskId,
        String aiOptimizeStatus,
        String aiOptimizeReason,
        boolean alreadyOptimized,
        int version
) {
}
