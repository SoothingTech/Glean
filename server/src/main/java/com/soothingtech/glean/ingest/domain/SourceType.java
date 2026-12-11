package com.soothingtech.glean.ingest.domain;

import com.fasterxml.jackson.annotation.JsonValue;
import com.soothingtech.glean.account.domain.ConsentLevel;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;

import java.util.Locale;

/**
 * 消息来源枚举（唯一来源对齐 docs/contract/enums.json 与 5.7.3.1 / 5.7.3.3）。
 * 接口/事件/落库统一使用 code；展示文案仅用于前端。
 */
public enum SourceType {

    QQ("QQ", "QQ", "QQ", ConsentLevel.L2),
    /** QQ 官方机器人：平台 Gateway 事件由桥接进程转发，与 OneBot 的 id 空间不同 */
    QQ_OFFICIAL("QQ_OFFICIAL", "QQ_OFFICIAL", "QQ 官方", ConsentLevel.L2),
    WECHAT("WECHAT", "WECHAT", "微信", ConsentLevel.L2),
    MANUAL("MANUAL", "MANUAL", "手动", ConsentLevel.L1),
    NOTIFY("NOTIFY", "NOTIFY", "通知", ConsentLevel.L3);

    private final String code;
    private final String db;
    private final String label;
    private final ConsentLevel requiredConsent;

    SourceType(String code, String db, String label, ConsentLevel requiredConsent) {
        this.code = code;
        this.db = db;
        this.label = label;
        this.requiredConsent = requiredConsent;
    }

    @JsonValue
    public String code() {
        return code;
    }

    public String db() {
        return db;
    }

    public String label() {
        return label;
    }

    public ConsentLevel requiredConsent() {
        return requiredConsent;
    }

    public boolean isBot() {
        return this == QQ || this == QQ_OFFICIAL || this == WECHAT;
    }

    /**
     * 是否存在可观测的连接通道（QQ 反向 WebSocket 与 QQ 官方网关）。
     *
     * <p>其余来源（微信 iLink、手动投递、通知上报）只有「启用」概念，
     * 收到消息也只代表「最近有活动」，不应把展示状态推成「已连接」。
     */
    public boolean hasConnectionChannel() {
        return this == QQ || this == QQ_OFFICIAL;
    }


    /**
     * 解析原始来源标识；不支持的来源按 5.8.1 返回 HTTP 200 + E1001。
     */
    public static SourceType fromRaw(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new BizException(ErrorCodes.UNSUPPORTED_SOURCE, 200, "该来源暂不支持，可转发给助手");
        }
        String normalized = raw.trim().toUpperCase(Locale.ROOT);
        for (SourceType type : values()) {
            if (type.code.equals(normalized)) {
                return type;
            }
        }
        throw new BizException(ErrorCodes.UNSUPPORTED_SOURCE, 200, "该来源暂不支持，可转发给助手");
    }
}
