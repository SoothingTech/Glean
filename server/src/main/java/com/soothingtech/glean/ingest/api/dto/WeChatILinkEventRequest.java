package com.soothingtech.glean.ingest.api.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.soothingtech.glean.ingest.app.IngestApplicationService;

import java.time.OffsetDateTime;

/** 微信 iLink / ClawBot 回调载荷（5.7.3.3 第 216 行） */
public record WeChatILinkEventRequest(
        @JsonAlias("msgid") String msgId,
        @JsonAlias("from_user") String fromUser,
        String senderId,
        @JsonAlias("room_id") String roomId,
        String conversationId,
        String content,
        String text,
        @JsonAlias("msg_type") String msgType,
        @JsonAlias("create_time") Long createTime,
        OffsetDateTime capturedAt
) {

    public String resolvedMsgId() {
        return msgId == null || msgId.isBlank() ? null : msgId.trim();
    }

    public String resolvedSenderId() {
        if (senderId != null && !senderId.isBlank()) {
            return senderId.trim();
        }
        return fromUser == null || fromUser.isBlank() ? null : fromUser.trim();
    }

    public String resolvedConversationId() {
        if (conversationId != null && !conversationId.isBlank()) {
            return conversationId.trim();
        }
        return roomId == null || roomId.isBlank() ? null : roomId.trim();
    }

    public String resolvedText() {
        if (text != null && !text.isBlank()) {
            return text;
        }
        return content == null ? "" : content;
    }

    public OffsetDateTime resolvedCapturedAt() {
        if (capturedAt != null) {
            return capturedAt;
        }
        return IngestApplicationService.parseEpochSeconds(createTime);
    }
}
