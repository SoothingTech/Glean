package com.soothingtech.glean.task.llm;

import java.time.OffsetDateTime;

/**
 * 一次生效的大模型配置（内存态，含明文 API Key）。
 *
 * <p>只允许在服务端进程内使用：落盘时 Key 必须加密，接口返回时只给 {@link #apiKeyHint()}。
 *
 * @param enabled         是否启用模型抽取
 * @param provider        供应商标识（deepseek / qwen / openai / ollama / custom…）
 * @param baseUrl         OpenAI 兼容接口地址
 * @param model           模型名
 * @param apiKey          明文 API Key；本地 Ollama 可为空
 * @param temperature     采样温度
 * @param maxOutputTokens 单次最大输出 token
 * @param jsonMode        是否要求 response_format=json_object
 * @param updatedAt       配置更新时间
 * @param source          来源：LOCAL / ENV / NONE
 */
public record LlmConfig(
        boolean enabled,
        String provider,
        String baseUrl,
        String model,
        String apiKey,
        double temperature,
        int maxOutputTokens,
        boolean jsonMode,
        OffsetDateTime updatedAt,
        String source
) {

    public static final String SOURCE_LOCAL = "LOCAL";
    public static final String SOURCE_ENV = "ENV";
    public static final String SOURCE_NONE = "NONE";

    /** 有地址、有模型且开关打开，才允许真正调用模型 */
    public boolean isActive() {
        return enabled && notBlank(baseUrl) && notBlank(model);
    }

    public boolean hasApiKey() {
        return notBlank(apiKey);
    }

    /** 只暴露末四位，供界面确认；绝不返回明文 */
    public String apiKeyHint() {
        return hint(apiKey);
    }

    public static String hint(String key) {
        if (key == null || key.isBlank()) {
            return null;
        }
        String trimmed = key.trim();
        if (trimmed.length() <= 4) {
            return "****";
        }
        return "****" + trimmed.substring(trimmed.length() - 4);
    }

    private static boolean notBlank(String value) {
        return value != null && !value.isBlank();
    }
}
