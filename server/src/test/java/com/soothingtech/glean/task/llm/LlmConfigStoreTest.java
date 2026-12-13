package com.soothingtech.glean.task.llm;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.task.config.ExtractionProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 本机配置的加密落盘、Key 掩码、删除回退与校验。 */
class LlmConfigStoreTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @TempDir
    Path tempDir;

    @Test
    void savesEncryptedKeyAndOnlyReturnsMaskedHint() throws Exception {
        LlmConfigStore store = store(properties(false));
        UUID userId = UUID.randomUUID();

        LlmConfigView view = store.save(userId, new LlmConfigUpdate(
                true, "deepseek", "https://api.deepseek.com/v1",
                "deepseek-chat", "sk-secret-1234", 0.0, 600, true));

        assertThat(view.enabled()).isTrue();
        assertThat(view.source()).isEqualTo(LlmConfig.SOURCE_LOCAL);
        assertThat(view.hasApiKey()).isTrue();
        assertThat(view.apiKeyHint()).isEqualTo("****1234");
        assertThat(view.configPath()).contains(userId.toString());

        String raw = Files.readString(tempDir.resolve(userId + ".json"), StandardCharsets.UTF_8);
        assertThat(raw).doesNotContain("sk-secret-1234").contains("apiKeyEnc");

        LlmConfig resolved = store.resolve(userId);
        assertThat(resolved.isActive()).isTrue();
        assertThat(resolved.apiKey()).isEqualTo("sk-secret-1234");
        assertThat(resolved.model()).isEqualTo("deepseek-chat");
    }

    @Test
    void keepsExistingKeyWhenUpdateOmitsApiKey() {
        LlmConfigStore store = store(properties(false));
        UUID userId = UUID.randomUUID();
        store.save(userId, new LlmConfigUpdate(
                true, "deepseek", "https://api.deepseek.com/v1",
                "deepseek-chat", "sk-secret-1234", 0.0, 600, true));

        LlmConfigView updated = store.save(userId, new LlmConfigUpdate(
                true, "deepseek", "https://api.deepseek.com/v1",
                "deepseek-reasoner", null, 0.2, 800, false));

        assertThat(updated.model()).isEqualTo("deepseek-reasoner");
        assertThat(updated.hasApiKey()).isTrue();
        assertThat(store.resolve(userId).apiKey()).isEqualTo("sk-secret-1234");
    }

    @Test
    void deleteFallsBackToEnvironmentConfig() {
        ExtractionProperties properties = properties(true);
        LlmConfigStore store = store(properties);
        UUID userId = UUID.randomUUID();
        store.save(userId, new LlmConfigUpdate(
                true, "deepseek", "https://local.example/v1",
                "local-model", "local-key", 0.0, 600, true));

        assertThat(store.resolve(userId).baseUrl()).isEqualTo("https://local.example/v1");

        LlmConfigView afterDelete = store.delete(userId);

        assertThat(afterDelete.source()).isEqualTo(LlmConfig.SOURCE_ENV);
        assertThat(afterDelete.baseUrl()).isEqualTo("https://env.example/v1");
        assertThat(store.resolve(userId).apiKey()).isEqualTo("env-key");
    }

    @Test
    void rejectsNonHttpBaseUrl() {
        LlmConfigStore store = store(properties(false));

        assertThatThrownBy(() -> store.save(UUID.randomUUID(), new LlmConfigUpdate(
                true, "custom", "ftp://example.com/v1",
                "model", "key", 0.0, 600, true)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("http");
    }

    private ExtractionProperties properties(boolean envEnabled) {
        ExtractionProperties properties = new ExtractionProperties();
        properties.setEnabled(envEnabled);
        properties.setLocalConfigEnabled(true);
        properties.setConfigDir(tempDir.toString());
        properties.setBaseUrl("https://env.example/v1");
        properties.setModel("env-model");
        properties.setApiKey("env-key");
        return properties;
    }

    private LlmConfigStore store(ExtractionProperties properties) {
        return new LlmConfigStore(properties, objectMapper,
                new LlmConnectionTester(properties, objectMapper));
    }
}
