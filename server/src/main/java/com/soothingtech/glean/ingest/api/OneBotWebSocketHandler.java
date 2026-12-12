package com.soothingtech.glean.ingest.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.ingest.api.dto.QqOneBotEventRequest;
import com.soothingtech.glean.ingest.app.IngestApplicationService;
import com.soothingtech.glean.ingest.domain.SourceType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Component;
import org.springframework.web.socket.CloseStatus;
import org.springframework.web.socket.TextMessage;
import org.springframework.web.socket.WebSocketSession;
import org.springframework.web.socket.handler.TextWebSocketHandler;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;

/**
 * OneBot 11 反向 WebSocket 接入端点（/ws/onebot，5.7.3.3 第 215 行）。
 * 连接由 JwtAuthenticationFilter 鉴权，支持接收 OneBot 消息帧与心跳。
 */
@Component
public class OneBotWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(OneBotWebSocketHandler.class);

    /** 会话属性键：建立连接时记住 userId，保证 close 时一定取得回 */
    private static final String ATTR_USER_ID = "glean.onebot.userId";

    private final IngestApplicationService ingestService;
    private final ObjectMapper objectMapper;
    private final LiveSessionRegistry sessionRegistry;

    public OneBotWebSocketHandler(IngestApplicationService ingestService,
                                  ObjectMapper objectMapper,
                                  LiveSessionRegistry sessionRegistry) {
        this.ingestService = ingestService;
        this.objectMapper = objectMapper;
        this.sessionRegistry = sessionRegistry;
    }

    @Override
    public void afterConnectionEstablished(WebSocketSession session) throws IOException {
        AuthPrincipal principal = extractPrincipal(session);
        if (principal == null) {
            log.warn("OneBot 反向 WS 未携带有效令牌，直接关闭 sessionId={}", session.getId());
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }
        log.info("OneBot 反向 WS 已连接 userId={} sessionId={}", principal.userId(), session.getId());
        session.getAttributes().put(ATTR_USER_ID, principal.userId());
        if (sessionRegistry.register(principal.userId(), session.getId())) {
            markSource(principal.userId(), true, "反向 WS 已连接");
        }
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        // 优先用建立连接时记下的 userId：关闭阶段 session.getPrincipal() 未必还在
        Object attr = session.getAttributes().get(ATTR_USER_ID);
        java.util.UUID userId = attr instanceof java.util.UUID id
                ? id
                : (extractPrincipal(session) == null ? null : extractPrincipal(session).userId());
        if (userId == null) {
            log.warn("OneBot 反向 WS 断开但无法确认用户，跳过状态更新 sessionId={}", session.getId());
            return;
        }
        log.info("OneBot 反向 WS 已断开 userId={} status={}", userId, status);
        if (sessionRegistry.unregister(userId, session.getId())) {
            markSource(userId, false, "反向 WS 已断开");
        }
    }



    private void markSource(java.util.UUID userId, boolean connected, String note) {
        try {
            if (connected) {
                ingestService.markSourceConnected(userId, SourceType.QQ);
            } else {
                ingestService.markSourceDisconnected(userId, SourceType.QQ, note);
            }
        } catch (RuntimeException e) {
            // 状态写入失败不应影响连接本身
            log.warn("更新 QQ 连接状态失败 userId={} connected={}", userId, connected, e);
        }
    }

    @Override
    protected void handleTextMessage(WebSocketSession session, TextMessage message) throws IOException {
        AuthPrincipal principal = extractPrincipal(session);
        if (principal == null) {
            session.close(CloseStatus.POLICY_VIOLATION);
            return;
        }

        QqOneBotEventRequest event;
        try {
            event = objectMapper.readValue(message.getPayload(), QqOneBotEventRequest.class);
        } catch (RuntimeException e) {
            log.warn("OneBot 事件 JSON 格式不合法，忽略 sessionId={}", session.getId(), e);
            return;
        }

        if ("meta_event".equalsIgnoreCase(event.postType())) {
            ingestService.markSourceConnected(principal.userId(), SourceType.QQ);
            return;
        }

        try {
            ingestService.submitQqOneBot(principal.userId(), event);
        } catch (BizException ex) {
            log.warn("OneBot 消息入库失败 code={} message={}", ex.getCode(), ex.getMessage());
        } catch (RuntimeException ex) {
            // 单条消息处理失败不应断开整条反向 WS；保留连接等待后续消息
            log.warn("OneBot 消息处理异常 sessionId={}", session.getId(), ex);
        }
    }

    private static AuthPrincipal extractPrincipal(WebSocketSession session) {
        if (session.getPrincipal() instanceof Authentication auth
                && auth.getPrincipal() instanceof AuthPrincipal p) {
            return p;
        }
        return null;
    }
}
