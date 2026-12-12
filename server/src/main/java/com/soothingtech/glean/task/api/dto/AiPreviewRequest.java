package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;

/**
 * POST /api/v1/ai/preview 请求。
 *
 * @param text       待处理文本（手动文本 / OCR 合并文本 / ASR 转写）
 * @param capturedAt 文本捕获时间，用于解析“明天”“今晚”等相对时间；空则用当前时间
 */
public record AiPreviewRequest(
        String text,
        OffsetDateTime capturedAt
) {
}
