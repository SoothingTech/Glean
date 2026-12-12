package com.soothingtech.glean.account.domain;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;

import java.util.Locale;
import java.util.Map;

/**
 * 自动入程档位（存储在 {@code consent.scope.autoScheduleMode}）。
 *
 * <ul>
 *   <li>{@link #CONSERVATIVE}：保守模式，所有识别到的待办先进入收件箱，由人工确认后再入程</li>
 *   <li>{@link #BALANCED}：平衡模式（默认），高置信且要素齐全且无冲突自动入程</li>
 *   <li>{@link #AGGRESSIVE}：全自动模式，中高置信且有时间且无冲突优先自动入程</li>
 * </ul>
 */
public enum AutoScheduleMode {

    CONSERVATIVE,
    BALANCED,
    AGGRESSIVE;

    public static final AutoScheduleMode DEFAULT = BALANCED;
    public static final String SCOPE_KEY = "autoScheduleMode";

    public static AutoScheduleMode parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                    "自动入程档位不能为空，可选 CONSERVATIVE / BALANCED / AGGRESSIVE");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (AutoScheduleMode mode : values()) {
            if (mode.name().equals(normalized)) {
                return mode;
            }
        }
        throw new BizException(ErrorCodes.BAD_REQUEST, 400,
                "未知自动入程档位：" + raw + "（可选 CONSERVATIVE / BALANCED / AGGRESSIVE）");
    }

    /** 从 consent.scope 读取；缺失或异常值一律回退默认 BALANCED */
    public static AutoScheduleMode fromScope(Map<String, Object> scope) {
        if (scope == null) {
            return DEFAULT;
        }
        Object raw = scope.get(SCOPE_KEY);
        if (raw == null) {
            return DEFAULT;
        }
        String text = String.valueOf(raw).trim().toUpperCase(Locale.ROOT);
        for (AutoScheduleMode mode : values()) {
            if (mode.name().equals(text)) {
                return mode;
            }
        }
        return DEFAULT;
    }
}
