package com.soothingtech.glean.ingest.api.dto;

import java.time.OffsetDateTime;

/**
 * QQ 官方机器人登录状态（采集页「QQBot」页签）。
 *
 * <p>凭据只回显打码后的 AppID 与 AppSecret 末四位；{@code state} 为网关真实连接状态，
 * 与 YML 环境变量凭据共用同一状态机。
 */
public record QqOfficialLoginView(
        boolean loggedIn,
        String mode,
        String appId,
        String appSecretHint,
        String bindPhone,
        String state,
        String botName,
        String lastError,
        OffsetDateTime updatedAt) {

    /** 凭据来源：页面登录 / 环境变量 / 无 */
    public static final String MODE_PAGE = "PAGE";
    public static final String MODE_ENV = "ENV";
    public static final String MODE_NONE = "NONE";
}
