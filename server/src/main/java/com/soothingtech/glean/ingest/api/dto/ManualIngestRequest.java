package com.soothingtech.glean.ingest.api.dto;

import java.time.OffsetDateTime;
import java.util.Map;

/** 手动投递请求（JSON 模式，5.7.3.3） */
public record ManualIngestRequest(
        String text,
        String channel,
        String conversationId,
        String senderId,
        OffsetDateTime capturedAt,
        String clientRequestId,
        /** 「AI处理」返回的短期 token；提交时用于复用预览结果，避免二次调用模型 */
        String aiPreviewId,
        /** 用户在预览里修改过的字段；提交时覆盖缓存/规则结果 */
        Map<String, Object> aiPreviewOverride
) {
}
