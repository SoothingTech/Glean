package com.soothingtech.glean.view.api.dto;

import java.time.OffsetDateTime;

/**
 * 收件箱条目的来源渠道摘要（由 message_fragment 投影）。
 */
public record InboxSourceView(
        String sourceType,
        String channelLabel,
        String conversation,
        String appName,
        OffsetDateTime sentAt
) {
}
