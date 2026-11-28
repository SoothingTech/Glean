package com.soothingtech.glean.ingest.api.dto;

import jakarta.validation.constraints.NotBlank;

import java.time.OffsetDateTime;

public record NotificationItemRequest(
        @NotBlank(message = "应用包名不能为空")
        String appPackage,
        String appName,
        String title,
        @NotBlank(message = "通知内容不能为空")
        String text,
        String senderId,
        String notificationId,
        OffsetDateTime capturedAt
) {
}
