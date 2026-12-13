package com.soothingtech.glean.task.api.dto;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;

/**
 * 任务详情（5.7.3.4 详情示例；plan 段属排程模块，本片不返回）。
 *
 * <p>B6：{@code evidence} 按 5.7.3:301 的<b>扁平映射</b>输出（如 {@code {time: {span, text}, type: {...}}}），
 * 由 {@code TaskQueryService} 在出参处投影；库里的 jsonb 仍然是带信封的结构，**不改库、不改文档**。
 */
public record TaskDetailView(
        UUID id,
        String title,
        String type,
        String typeLabel,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        UUID placeId,
        String placeName,
        BigDecimal confidence,
        String status,
        String statusLabel,
        String timePrecision,
        Map<String, Object> evidence,
        UUID sourceMessageId,
        TaskSourceView source,
        String degradedReason,
        int version,
        OffsetDateTime createdAt,
        OffsetDateTime updatedAt,
        String placeText,
        String senderLabel,
        String note,
        String aiOptimizeStatus,
        String aiOptimizeReason,
        boolean canRestoreOriginal
) {
}
