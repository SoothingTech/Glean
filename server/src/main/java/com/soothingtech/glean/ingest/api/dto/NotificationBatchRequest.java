package com.soothingtech.glean.ingest.api.dto;

import jakarta.validation.Valid;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.Size;

import java.util.List;

/** 端侧通知批量上报请求（≤50 条/批，5.7.3.3 第 214 行） */
public record NotificationBatchRequest(
        @NotEmpty(message = "通知列表不能为空")
        @Size(max = 50, message = "单批最多上报 50 条通知")
        List<@Valid NotificationItemRequest> items,
        String clientRequestId
) {
}
