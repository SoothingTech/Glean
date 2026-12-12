package com.soothingtech.glean.task.llm;

import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.common.ErrorCodes;
import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.common.llm.LlmAvailability;
import com.soothingtech.glean.task.config.ExtractionProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.OffsetDateTime;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 每个用户一份的本机大模型配置。
 *
 * <p>落盘位置：{@code data/llm/<userId>.json}（默认），API Key 用 {@link LocalSecretCipher}
 * 加密后写入 {@code apiKeyEnc}，目录已在 .gitignore 中。这里不接触数据库。
 *
 * <p>解析优先级：本机文件 > 环境变量（{@code GLEAN_LLM_*}）。
 * 本机文件存在但 {@code enabled=false} 时视为用户主动关闭，不再回退环境变量。
 */
@Component
public class LlmConfigStore implements LlmAvailability {

    private static final Logger log = LoggerFactory.getLogger(LlmConfigStore.class);
    private static final String DEFAULT_PROVIDER = "custom";
    private static final int MAX_PROVIDER_LENGTH = 40;
    private static final int MAX_BASE_URL_LENGTH = 500;
    private static final int MAX_MODEL_LENGTH = 120;
    private static final int MAX_API_KEY_LENGTH = 500;
    private static final int MAX_OUTPUT_TOKENS = 8192;

    private final ExtractionProperties properties;
    private final ObjectMapper objectMapper;
    private final LlmConnectionTester tester;
    private final Path rootDir;
    private final Path keyFile;
    private final boolean localEnabled;
    private final Map<String, LlmConfig> cache = new ConcurrentHashMap<>();
    /** 懒加载：密钥文件不可写时只让保存操作失败，不拖垮应用启动 */
    private volatile LocalSecretCipher cipher;

    public LlmConfigStore(ExtractionProperties properties,
                          ObjectMapper objectMapper,
                          LlmConnectionTester tester) {
        this.properties = properties;
        this.objectMapper = objectMapper;
        this.tester = tester;
        this.rootDir = Path.of(properties.getConfigDir()).toAbsolutePath().normalize();
        this.keyFile = rootDir.resolve(".secret.key");
        this.localEnabled = properties.isLocalConfigEnabled();
    }

    /** 抽取时使用：本机配置优先，缺失时回退环境变量 */
    public LlmConfig resolve(UUID userId) {
        if (!localEnabled) {
            return envConfig();
        }
        LlmConfig local = readLocal(userId);
        return local != null ? local : envConfig();
    }

    /** ingest 初筛用：规则未命中时，大模型启用则继续投递事件 */
    @Override
    public boolean isActive(UUID userId) {
        return resolve(userId).isActive();
    }

    public boolean hasLocalConfig(UUID userId) {
        return localEnabled && Files.exists(configFile(userId));
    }

    public LlmConfigView view(UUID userId) {
        LlmConfig config = resolve(userId);
        String path = localEnabled ? displayPath(userId) : "";
        return LlmConfigView.from(config, path);
    }

    public LlmConfigView save(UUID userId, LlmConfigUpdate update) {
        requireLocalEnabled();
        LlmConfig merged = merge(userId, update);
        validate(merged);
        OffsetDateTime now = OffsetDateTime.now(Times.ZONE);
        LlmConfig saved = new LlmConfig(
                merged.enabled(),
                merged.provider(),
                merged.baseUrl() == null ? "" : merged.baseUrl().trim(),
                merged.model() == null ? "" : merged.model().trim(),
                merged.apiKey(),
                merged.temperature(),
                merged.maxOutputTokens(),
                merged.jsonMode(),
                now,
                LlmConfig.SOURCE_LOCAL);
        write(userId, saved, now);
        cache.put(cacheKey(userId), saved);
        return LlmConfigView.from(saved, displayPath(userId));
    }

    public LlmConfigView delete(UUID userId) {
        requireLocalEnabled();
        cache.remove(cacheKey(userId));
        try {
            Files.deleteIfExists(configFile(userId));
        } catch (IOException e) {
            throw new BizException(ErrorCodes.INTERNAL_ERROR, 500, "删除本机大模型配置失败");
        }
        return view(userId);
    }

    /** 测试连接不落盘；即使开关关闭也允许测试当前表单 */
    public LlmTestResult test(UUID userId, LlmConfigUpdate update) {
        LlmConfig merged = merge(userId, update);
        LlmConfig probe = new LlmConfig(
                true,
                merged.provider(),
                merged.baseUrl(),
                merged.model(),
                merged.apiKey(),
                merged.temperature(),
                merged.maxOutputTokens(),
                merged.jsonMode(),
                merged.updatedAt(),
                merged.source());
        if (!probe.isActive()) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "请先填写接口地址和模型");
        }
        validate(probe);
        return tester.test(probe);
    }

    private LlmConfig merge(UUID userId, LlmConfigUpdate update) {
        LlmConfig base = localEnabled ? readLocal(userId) : null;
        boolean enabled = update.enabled() != null
                ? update.enabled()
                : (base != null ? base.enabled() : true);
        String provider = firstNonBlank(update.provider(),
                base != null ? base.provider() : DEFAULT_PROVIDER);
        String baseUrl = firstNonBlank(update.baseUrl(),
                base != null ? base.baseUrl() : properties.getBaseUrl());
        String model = firstNonBlank(update.model(),
                base != null ? base.model() : properties.getModel());
        String apiKey = update.apiKey() != null && !update.apiKey().isBlank()
                ? update.apiKey().trim()
                : (base != null ? base.apiKey() : properties.getApiKey());
        double temperature = update.temperature() != null
                ? update.temperature()
                : (base != null ? base.temperature() : properties.getTemperature());
        int maxOutputTokens = update.maxOutputTokens() != null
                ? update.maxOutputTokens()
                : (base != null ? base.maxOutputTokens() : properties.getMaxOutputTokens());
        boolean jsonMode = update.jsonMode() != null
                ? update.jsonMode()
                : (base != null ? base.jsonMode() : properties.isJsonMode());
        return new LlmConfig(enabled, provider, baseUrl, model, apiKey,
                temperature, maxOutputTokens, jsonMode,
                base != null ? base.updatedAt() : null,
                base != null ? LlmConfig.SOURCE_LOCAL : LlmConfig.SOURCE_ENV);
    }

    private void validate(LlmConfig config) {
        if (config.provider() != null && config.provider().length() > MAX_PROVIDER_LENGTH) {
            throw badRequest("供应商标识过长");
        }
        if (config.baseUrl() != null && config.baseUrl().length() > MAX_BASE_URL_LENGTH) {
            throw badRequest("接口地址过长");
        }
        if (config.model() != null && config.model().length() > MAX_MODEL_LENGTH) {
            throw badRequest("模型名过长");
        }
        if (config.apiKey() != null && config.apiKey().length() > MAX_API_KEY_LENGTH) {
            throw badRequest("API Key 过长");
        }
        if (config.temperature() < 0.0 || config.temperature() > 2.0) {
            throw badRequest("温度需在 0 到 2 之间");
        }
        if (config.maxOutputTokens() < 1 || config.maxOutputTokens() > MAX_OUTPUT_TOKENS) {
            throw badRequest("最大输出 Token 需在 1 到 " + MAX_OUTPUT_TOKENS + " 之间");
        }
        if (config.isActive()) {
            validateBaseUrl(config.baseUrl());
        } else if (config.enabled()) {
            throw badRequest("启用大模型抽取时必须填写接口地址和模型");
        }
    }

    private static void validateBaseUrl(String baseUrl) {
        if (baseUrl == null || baseUrl.isBlank()) {
            throw badRequest("接口地址不能为空");
        }
        try {
            URI uri = URI.create(baseUrl.trim());
            String scheme = uri.getScheme();
            if (scheme == null
                    || (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme))
                    || uri.getHost() == null) {
                throw badRequest("接口地址需为 http(s) URL");
            }
        } catch (IllegalArgumentException e) {
            throw badRequest("接口地址格式不合法");
        }
    }

    private LlmConfig readLocal(UUID userId) {
        String key = cacheKey(userId);
        LlmConfig cached = cache.get(key);
        if (cached != null) {
            return cached;
        }
        Path file = configFile(userId);
        if (!Files.exists(file)) {
            return null;
        }
        try {
            JsonNode root = objectMapper.readTree(Files.readString(file, StandardCharsets.UTF_8));
            String apiKey = cipher().decrypt(root.path("apiKeyEnc").asString(""));
            if ((apiKey == null || apiKey.isBlank()) && properties.getApiKey() != null
                    && !properties.getApiKey().isBlank()) {
                // 从环境变量迁移到本机配置时，没有重新输入 Key 也能继续用
                apiKey = properties.getApiKey();
            }
            LlmConfig config = new LlmConfig(
                    root.path("enabled").asBoolean(true),
                    root.path("provider").asString(DEFAULT_PROVIDER),
                    root.path("baseUrl").asString(""),
                    root.path("model").asString(""),
                    apiKey,
                    root.path("temperature").isNumber() ? root.path("temperature").asDouble() : 0.0,
                    root.path("maxOutputTokens").isNumber() ? root.path("maxOutputTokens").asInt() : 2048,
                    root.path("jsonMode").asBoolean(true),
                    parseTime(root.path("updatedAt").asString(""), file),
                    LlmConfig.SOURCE_LOCAL);
            cache.put(key, config);
            return config;
        } catch (RuntimeException | IOException e) {
            // 配置损坏时退回环境变量，不让抽取链路失败；日志不包含 Key
            log.warn("本机大模型配置读取失败 path={} error={}", file, e.getClass().getSimpleName());
            return null;
        }
    }

    private void write(UUID userId, LlmConfig config, OffsetDateTime now) {
        String encryptedKey = "";
        if (config.apiKey() != null && !config.apiKey().isBlank()) {
            try {
                encryptedKey = cipher().encrypt(config.apiKey());
            } catch (RuntimeException e) {
                throw new BizException(ErrorCodes.INTERNAL_ERROR, 500,
                        "无法创建本机密钥文件，请检查 " + rootDir + " 目录权限");
            }
        }

        ObjectNode node = objectMapper.createObjectNode();
        node.put("version", 1);
        node.put("enabled", config.enabled());
        node.put("provider", config.provider());
        node.put("baseUrl", config.baseUrl());
        node.put("model", config.model());
        node.put("apiKeyEnc", encryptedKey);
        node.put("temperature", config.temperature());
        node.put("maxOutputTokens", config.maxOutputTokens());
        node.put("jsonMode", config.jsonMode());
        node.put("updatedAt", now.toString());

        Path file = configFile(userId);
        try {
            Files.createDirectories(rootDir);
            Path temp = Files.createTempFile(rootDir, "llm-", ".tmp");
            Files.writeString(temp, objectMapper.writeValueAsString(node), StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } catch (IOException e) {
            throw new BizException(ErrorCodes.INTERNAL_ERROR, 500, "保存本机大模型配置失败");
        }
    }

    private LlmConfig envConfig() {
        boolean active = properties.isEnabled() && properties.isConfigured();
        return new LlmConfig(
                active,
                active ? "env" : DEFAULT_PROVIDER,
                properties.getBaseUrl(),
                properties.getModel(),
                properties.getApiKey(),
                properties.getTemperature(),
                properties.getMaxOutputTokens(),
                properties.isJsonMode(),
                null,
                active ? LlmConfig.SOURCE_ENV : LlmConfig.SOURCE_NONE);
    }

    private Path configFile(UUID userId) {
        return rootDir.resolve(cacheKey(userId) + ".json");
    }

    private String displayPath(UUID userId) {
        return Path.of(properties.getConfigDir(), cacheKey(userId) + ".json")
                .toString().replace('\\', '/');
    }

    private static String cacheKey(UUID userId) {
        return userId == null ? "default" : userId.toString();
    }

    private static OffsetDateTime parseTime(String raw, Path file) {
        if (raw != null && !raw.isBlank()) {
            try {
                return Times.of(OffsetDateTime.parse(raw));
            } catch (RuntimeException ignored) {
                // 回退到文件修改时间
            }
        }
        try {
            return Times.of(Files.getLastModifiedTime(file).toInstant()
                    .atZone(Times.ZONE).toOffsetDateTime());
        } catch (IOException | RuntimeException ignored) {
            return null;
        }
    }

    private void requireLocalEnabled() {
        if (!localEnabled) {
            throw new BizException(ErrorCodes.BAD_REQUEST, 400, "当前环境已禁用本机大模型配置");
        }
    }

    private LocalSecretCipher cipher() {
        LocalSecretCipher local = cipher;
        if (local == null) {
            synchronized (this) {
                local = cipher;
                if (local == null) {
                    local = new LocalSecretCipher(keyFile);
                    cipher = local;
                }
            }
        }
        return local;
    }

    private static BizException badRequest(String message) {
        return new BizException(ErrorCodes.BAD_REQUEST, 400, message);
    }

    private static String firstNonBlank(String first, String fallback) {
        return first != null && !first.isBlank() ? first.trim() : fallback;
    }
}
