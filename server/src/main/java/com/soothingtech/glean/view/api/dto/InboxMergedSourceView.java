package com.soothingtech.glean.view.api.dto;

import java.time.OffsetDateTime;
import java.util.UUID;

/** 多渠道合并卡片中的单条来源消息（含主任务原始消息及后续挂载的重复消息） */
public record InboxMergedSourceView(
        UUID messageId,
        boolean primary,
        String sender,
        String sourceText,
        InboxSourceView source,
        OffsetDateTime capturedAt
) {
}
