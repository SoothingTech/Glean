package com.soothingtech.glean.account.api.dto;

import java.time.OffsetDateTime;

/** GET / PUT /api/v1/consent/auto-schedule 响应 */
public record AutoScheduleView(
        String mode,
        OffsetDateTime updatedAt
) {
}
