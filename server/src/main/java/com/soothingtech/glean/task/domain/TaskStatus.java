package com.soothingtech.glean.task.domain;

import com.fasterxml.jackson.annotation.JsonValue;

/** 任务状态，取值与 docs/contract/enums.json 的 TaskStatus 一致。 */
public enum TaskStatus {

    CANDIDATE,
    PENDING_CONFIRM,
    CONFIRMED,
    SCHEDULED,
    DONE,
    CANCELLED,
    EXPIRED;

    @JsonValue
    public String code() {
        return name();
    }

    public static TaskStatus parse(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return TaskStatus.valueOf(raw.trim().toUpperCase());
    }
}
