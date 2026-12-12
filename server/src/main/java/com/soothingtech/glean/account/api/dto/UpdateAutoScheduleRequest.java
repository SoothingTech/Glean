package com.soothingtech.glean.account.api.dto;

import com.soothingtech.glean.account.domain.AutoScheduleMode;

/** PUT /api/v1/consent/auto-schedule 请求体 */
public record UpdateAutoScheduleRequest(String mode) {

    public AutoScheduleMode toMode() {
        return AutoScheduleMode.parse(mode);
    }
}
