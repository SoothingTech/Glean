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

    /** 单次调用超时（毫秒） */
    private long timeoutMs = 8000;

    /** 送入模型的最大字符数，超出截断 */
    private int maxInputChars = 500;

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

    public long getTimeoutMs() {
        return timeoutMs;
    }

    public void setTimeoutMs(long timeoutMs) {
        this.timeoutMs = timeoutMs;
    }

    public int getMaxInputChars() {
        return maxInputChars;
    }

    public void setMaxInputChars(int maxInputChars) {
        this.maxInputChars = maxInputChars;
    }
}
