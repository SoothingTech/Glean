package com.soothingtech.glean.ingest.api.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.soothingtech.glean.ingest.app.IngestApplicationService;

import java.time.OffsetDateTime;
import java.util.Map;

/**
 * QQ OneBot 11 上报载荷（兼容标准 snake_case 与驼峰字段）。
 */
public record QqOneBotEventRequest(
        @JsonAlias("post_type") String postType,
        @JsonAlias("message_type") String messageType,
        @JsonAlias("group_id") String groupId,
        @JsonAlias("user_id") String userId,
        @JsonAlias("sender_id") String senderId,
        @JsonAlias("message_id") String messageId,
        @JsonAlias("raw_message") String rawMessage,
        Object message,
        String text,
        @JsonAlias("self_id") String selfId,
        Long time,
        OffsetDateTime capturedAt,
        Map<String, Object> sender,
        String echo
) {

    public String resolvedMessageType() {
        if (messageType != null && !messageType.isBlank()) {
            return messageType.trim();
        }
        return groupId != null && !groupId.isBlank() ? "group" : "private";
    }

    public String resolvedGroupId() {
        return groupId == null || groupId.isBlank() ? null : groupId.trim();
    }

    public String resolvedSenderId() {
        if (senderId != null && !senderId.isBlank()) {
            return senderId.trim();
        }
        if (userId != null && !userId.isBlank()) {
            return userId.trim();
        }
        if (sender != null && sender.get("user_id") != null) {
            return String.valueOf(sender.get("user_id")).trim();
        }
        return null;
    }

    public String resolvedMessageId() {
        return messageId == null || messageId.isBlank() ? null : messageId.trim();
    }

    public String resolvedText() {
        if (text != null && !text.isBlank()) {
            return text;
        }
        if (rawMessage != null && !rawMessage.isBlank()) {
            return rawMessage;
        }
        if (message instanceof String str) {
            return str;
        }
        return message == null ? "" : String.valueOf(message);
    }

    public OffsetDateTime resolvedCapturedAt() {
        if (capturedAt != null) {
            return capturedAt;
        }
        return IngestApplicationService.parseEpochSeconds(time);
    }
}
