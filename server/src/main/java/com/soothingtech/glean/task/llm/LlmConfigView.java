package com.soothingtech.glean.task.llm;

import java.time.OffsetDateTime;

/**
 * GET /api/v1/llm/config 的响应：绝不包含明文 API Key。
 *
 * @param configPath 本机配置文件的相对路径，用于向用户说明 Key 存在哪里
 */
public record LlmConfigView(
        boolean enabled,
        String provider,
        String baseUrl,
        String model,
        boolean hasApiKey,
        String apiKeyHint,
        double temperature,
        int maxOutputTokens,
        boolean jsonMode,
        String source,
        String configPath,
        OffsetDateTime updatedAt
) {

    public static LlmConfigView from(LlmConfig config, String configPath) {
        return new LlmConfigView(
                config.enabled(),
                config.provider(),
                config.baseUrl(),
                config.model(),
                config.hasApiKey(),
                config.apiKeyHint(),
                config.temperature(),
                config.maxOutputTokens(),
                config.jsonMode(),
                config.source(),
                configPath,
                config.updatedAt());
    }
}
