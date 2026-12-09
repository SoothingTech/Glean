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
        String configured = properties.getBot().getAllowedOrigins();
        String[] origins = (configured == null || configured.isBlank())
                ? new String[]{"*"}
                : configured.split("\\s*,\\s*");
        registry.addHandler(oneBotWebSocketHandler, "/ws/onebot")
                .setAllowedOrigins(origins);
    }
}
