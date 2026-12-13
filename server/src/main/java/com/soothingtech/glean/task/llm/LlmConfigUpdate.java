package com.soothingtech.glean.task.llm;

/**
 * PUT /api/v1/llm/config 与 POST /api/v1/llm/test 的请求体。
 *
 * <p>字段用包装类型：{@code null} 表示“沿用已保存的值”，便于前端只改其中几项。
 * {@code apiKey} 为空字符串或 null 时保留已有 Key；要彻底清除请调用 DELETE 配置。
 */
public record LlmConfigUpdate(
        Boolean enabled,
        String provider,
        String baseUrl,
        String model,
        String apiKey,
        Double temperature,
        Integer maxOutputTokens,
        Boolean jsonMode
) {
}
