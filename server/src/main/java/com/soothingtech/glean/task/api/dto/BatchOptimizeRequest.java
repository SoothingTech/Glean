package com.soothingtech.glean.task.api.dto;

import java.util.List;
import java.util.UUID;

/**
 * 批量手动触发 AI 优化的请求体（POST /api/v1/tasks/batch/ai-optimize）。
 */
public record BatchOptimizeRequest(List<UUID> taskIds) {
}
