package com.soothingtech.glean.task.api.dto;

import java.util.List;
import java.util.UUID;

/**
 * 批量手动 AI 优化响应（部分成功语义，与 /tasks/batch 保持一致）。
 */
public record BatchOptimizeResponse(
        int acceptedCount,
        int skippedCount,
        int failedCount,
        List<ItemResult> results
) {

    public record ItemResult(
            UUID taskId,
            String aiOptimizeStatus,
            boolean ok,
            String code,
            String message
    ) {
    }
}
