package com.soothingtech.glean.ingest.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 本地媒体 AI 服务（media-ai: RapidOCR + SenseVoice）连接配置。
 */
@ConfigurationProperties(prefix = "glean.media-ai")
public class MediaAiProperties {

    private boolean enabled = true;
    private String baseUrl = "http://127.0.0.1:8001";
    private int connectTimeoutMs = 5000;
    private int readTimeoutMs = 90000;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public int getConnectTimeoutMs() {
        return connectTimeoutMs;
    }

    public void setConnectTimeoutMs(int connectTimeoutMs) {
        this.connectTimeoutMs = connectTimeoutMs;
    }

    public int getReadTimeoutMs() {
        return readTimeoutMs;
    }

    public void setReadTimeoutMs(int readTimeoutMs) {
        this.readTimeoutMs = readTimeoutMs;
    }
}
