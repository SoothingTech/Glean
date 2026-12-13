package com.soothingtech.glean.task.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 大模型抽取的开关与参数（#35）。
 *
 * <p>默认关闭：没有配置真实模型时，抽取只走规则，行为与 #30 完全一致。
 * 打开后规则结果仍然优先，模型只补齐规则没判出的字段。
 */
@ConfigurationProperties(prefix = "glean.task.extract")
public class ExtractionProperties {

    /** 是否启用模型抽取；关闭时只跑规则 */
    private boolean enabled = false;

    /** 提示词版本，随抽取结果落库，便于换词后回归对比 */
    private String promptVersion = "extract/v1";

    /** 模型标识（供应商/型号），空表示未配置 */
    private String model = "";

    /** OpenAI 兼容接口地址，例如 https://api.deepseek.com/v1；空表示未配置 */
    private String baseUrl = "";

    /** 接口密钥；本地 Ollama / vLLM 可不填，留空时不发送 Authorization 头 */
    private String apiKey = "";

    /** 采样温度；抽取任务建议 0，保证可复现 */
    private double temperature = 0.0;

    /** 单次返回的最大 token 数；推理模型会先消耗 token 输出思考过程，默认给 2048 */
    private int maxOutputTokens = 2048;

    /** 单次调用超时（毫秒） */
    private long timeoutMs = 20000;

    /** 建立连接超时（毫秒） */
    private long connectTimeoutMs = 3000;

    /** 送入模型的最大字符数，超出截断 */
    private int maxInputChars = 500;

    /** 本机大模型配置目录：每个用户一个 JSON，密钥单独加密，不进数据库 */
    private String configDir = "data/llm";

    /** 是否允许读取本机配置；测试环境关闭，避免开发机上的真实 Key 被测试调用 */
    private boolean localConfigEnabled = true;

    /** 是否要求服务端返回 JSON 对象（response_format=json_object） */
    private boolean jsonMode = true;

    /** 是否已配置真实网关：有接口地址和模型名即可；密钥按供应商要求可选 */
    public boolean isConfigured() {
        return baseUrl != null && !baseUrl.isBlank()
                && model != null && !model.isBlank();
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getPromptVersion() {
        return promptVersion;
    }

    public void setPromptVersion(String promptVersion) {
        this.promptVersion = promptVersion;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    public int getMaxOutputTokens() {
        return maxOutputTokens;
    }

    public void setMaxOutputTokens(int maxOutputTokens) {
        this.maxOutputTokens = maxOutputTokens;
    }

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public long getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(long connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public boolean isJsonMode() {
        return jsonMode;
    }

    public void setJsonMode(boolean jsonMode) {
        this.jsonMode = jsonMode;
    }

    public int getMaxInputChars() {
        return maxInputChars;
    }

    public void setMaxInputChars(int maxInputChars) {
        this.maxInputChars = maxInputChars;
    }

    public String getConfigDir() {
        return configDir;
    }

    public void setConfigDir(String configDir) {
        this.configDir = configDir;
    }

    public boolean isLocalConfigEnabled() {
        return localConfigEnabled;
    }

    public void setLocalConfigEnabled(boolean localConfigEnabled) {
        this.localConfigEnabled = localConfigEnabled;
    }
}
