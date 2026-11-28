package com.soothingtech.glean.ingest.facade;

/** 幂等键包装类型（5.7.3.3 第 246 行） */
public record IdempotencyKey(String value) {

    public static IdempotencyKey of(String value) {
        return value == null || value.isBlank() ? null : new IdempotencyKey(value.trim());
    }

    public static IdempotencyKey none() {
        return null;
    }

    public boolean isPresent() {
        return value != null && !value.isBlank();
    }
}
