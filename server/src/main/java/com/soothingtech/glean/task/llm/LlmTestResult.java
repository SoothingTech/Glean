package com.soothingtech.glean.task.llm;

/**
 * 连接测试结果。失败也走成功响应包，{@code ok=false} 时由前端展示 {@code message}。
 */
public record LlmTestResult(
        boolean ok,
        long latencyMs,
        String model,
        String message
) {
}
