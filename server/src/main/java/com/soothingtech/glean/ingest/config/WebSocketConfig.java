package com.soothingtech.glean.ingest.config;

import com.soothingtech.glean.ingest.api.OneBotWebSocketHandler;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.socket.config.annotation.EnableWebSocket;
import org.springframework.web.socket.config.annotation.WebSocketConfigurer;
import org.springframework.web.socket.config.annotation.WebSocketHandlerRegistry;

@Configuration
@EnableWebSocket
public class WebSocketConfig implements WebSocketConfigurer {

    private final OneBotWebSocketHandler oneBotWebSocketHandler;
    private final IngestProperties properties;

    public WebSocketConfig(OneBotWebSocketHandler oneBotWebSocketHandler, IngestProperties properties) {
        this.oneBotWebSocketHandler = oneBotWebSocketHandler;
        this.properties = properties;
    }

    @Override
    public void registerWebSocketHandlers(WebSocketHandlerRegistry registry) {
        registry.addHandler(oneBotWebSocketHandler, "/ws/onebot")
                .setAllowedOrigins(resolveAllowedOrigins(properties.getBot().getAllowedOrigins()));
    }

    /**
     * 解析允许的来源列表：逗号分隔，逐项 trim；空值、全空 token 与全空结果都归一化为 {@code *}。
     *
     * <p>注意 {@code setAllowedOrigins} 是变长参数且按精确匹配，把
     * {@code "https://a.com,https://b.com"} 当成单个 origin 会让浏览器来源全部被拒。
     */
    static String[] resolveAllowedOrigins(String configured) {
        if (configured == null || configured.isBlank()) {
            return new String[]{"*"};
        }
        java.util.List<String> origins = new java.util.ArrayList<>();
        for (String part : configured.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                origins.add(trimmed);
            }
        }
        return origins.isEmpty() ? new String[]{"*"} : origins.toArray(new String[0]);
    }
}
