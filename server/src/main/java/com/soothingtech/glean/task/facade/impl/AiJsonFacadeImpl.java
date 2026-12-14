package com.soothingtech.glean.task.facade.impl;

import com.soothingtech.glean.task.facade.AiJsonFacade;
import com.soothingtech.glean.task.llm.LlmConfig;
import com.soothingtech.glean.task.llm.LlmConfigStore;
import com.soothingtech.glean.task.llm.OpenAiJsonClient;
import org.springframework.stereotype.Service;

import java.util.UUID;

@Service
public class AiJsonFacadeImpl implements AiJsonFacade {

    private final LlmConfigStore configStore;
    private final OpenAiJsonClient jsonClient;

    public AiJsonFacadeImpl(LlmConfigStore configStore, OpenAiJsonClient jsonClient) {
        this.configStore = configStore;
        this.jsonClient = jsonClient;
    }

    @Override
    public boolean isReady(UUID userId) {
        return configStore.resolve(userId).isReadyForOptimize();
    }

    @Override
    public String activeModel(UUID userId) {
        LlmConfig config = configStore.resolve(userId);
        return config.isReadyForOptimize() ? config.model() : null;
    }

    @Override
    public AiJsonResult chatJson(UUID userId, String systemPrompt, String userPrompt) {
        return toResult(jsonClient.chatJson(configStore.resolve(userId), systemPrompt, userPrompt));
    }

    @Override
    public AiJsonResult chatJson(UUID userId, String systemPrompt, String userPrompt, long totalTimeoutMs) {
        return toResult(jsonClient.chatJson(configStore.resolve(userId), systemPrompt, userPrompt, totalTimeoutMs));
    }

    private static AiJsonResult toResult(OpenAiJsonClient.CompletionResult result) {
        return new AiJsonResult(
                result.ok(),
                result.json(),
                result.errorCode(),
                result.errorMessage(),
                result.elapsedMs(),
                result.model());
    }
}
