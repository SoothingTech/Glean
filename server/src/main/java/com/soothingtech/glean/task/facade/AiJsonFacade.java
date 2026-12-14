package com.soothingtech.glean.task.facade;

import tools.jackson.databind.JsonNode;

import java.util.UUID;

/**
 * 跨模块只读/调用大模型 JSON 门面：供 plan 等模块复用用户本机大模型配置与 OpenAiJsonClient，
 * 遵守跨模块仅走 facade 包的架构约束，绝不向外暴露明文 API Key。
 */
public interface AiJsonFacade {

    /** 当前用户的大模型配置是否已启用且满足调用条件（云端需 API Key，本地 Ollama 免 Key） */
    boolean isReady(UUID userId);

    /** 当前生效模型名（未配置返回 null） */
    String activeModel(UUID userId);

    /** 使用当前用户配置的大模型执行结构化 JSON 对话（每次 HTTP 请求独立计时） */
    AiJsonResult chatJson(UUID userId, String systemPrompt, String userPrompt);

    /**
     * 使用当前用户配置的大模型执行结构化 JSON 对话，{@code totalTimeoutMs} 为本次调用
     * （含内部重试）的总时长预算；供 AI 排程等长输出场景与抽取模块的超时解耦。
     */
    AiJsonResult chatJson(UUID userId, String systemPrompt, String userPrompt, long totalTimeoutMs);

    record AiJsonResult(
            boolean ok,
            JsonNode json,
            String errorCode,
            String errorMessage,
            long elapsedMs,
            String model
    ) {
    }
}
