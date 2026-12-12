package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * AI 处理预览（POST /api/v1/ai/preview）。
 *
 * <p>只做同步抽取预览，不落库、不创建任务；用户确认后再走正常的采集提交流程。
 */
public record AiPreviewView(
        String previewId,
        String type,
        String typeLabel,
        String title,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        String timePrecision,
        String place,
        double confidence,
        Map<String, String> evidence,
        String degradedReason,
        boolean modelUsed,
        String modelError,
        String promptVersion
) {
}
