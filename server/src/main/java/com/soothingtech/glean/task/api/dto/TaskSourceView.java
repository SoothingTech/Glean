package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 任务来源原文（溯源，仅在详情返回） */
public record TaskSourceView(
        UUID messageId,
        String text,
        OffsetDateTime capturedAt,
        String conversationId,
        String sourceType,
        String channelLabel,
        String conversationName,
        String appName,
        String sender
) {
}
