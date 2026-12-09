package com.soothingtech.glean.ingest.api;

import com.soothingtech.glean.account.token.AuthPrincipal;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.ingest.api.dto.QqOneBotEventRequest;
import com.soothingtech.glean.ingest.app.IngestApplicationService;
import com.soothingtech.glean.ingest.domain.SourceType;
import com.soothingtech.glean.ingest.facade.IngestResult;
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
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * OneBot 11 反向 WebSocket 接入端点（/ws/onebot，5.7.3.3 第 215 行）。
 * 连接由 JwtAuthenticationFilter 鉴权，支持接收 OneBot 消息帧与心跳。
 */
@Component
public class OneBotWebSocketHandler extends TextWebSocketHandler {

    private static final Logger log = LoggerFactory.getLogger(OneBotWebSocketHandler.class);

    private final IngestApplicationService ingestService;
    private final ObjectMapper objectMapper;

    public OneBotWebSocketHandler(IngestApplicationService ingestService, ObjectMapper objectMapper) {
        this.ingestService = ingestService;
        this.objectMapper = objectMapper;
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
        markSource(principal.userId(), true, "反向 WS 已连接");
    }

    @Override
    public void afterConnectionClosed(WebSocketSession session, CloseStatus status) {
        AuthPrincipal principal = extractPrincipal(session);
        if (principal == null) {
            return;
        }
        log.info("OneBot 反向 WS 已断开 userId={} status={}", principal.userId(), status);
        markSource(principal.userId(), false, "反向 WS 已断开");
    }

    private void markSource(java.util.UUID userId, boolean online, String note) {
        try {
            ingestService.updateSourceStatus(userId, SourceType.QQ, online, note);
        } catch (RuntimeException e) {
            // 授权不足或状态写入失败不应影响连接本身
            log.warn("更新 QQ 来源状态失败 userId={} online={}", userId, online, e);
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
            sendReply(session, Map.of("status", "failed", "retcode", 1400, "message", "JSON 格式不合法"));
            return;
        }

        if ("meta_event".equalsIgnoreCase(event.postType())) {
            ingestService.updateSourceStatus(principal.userId(), SourceType.QQ, true, "OneBot WS 心跳正常");
            sendReply(session, buildAck("ok", 0, Map.of("heartbeat", true), event.echo()));
            return;
        }

        try {
            IngestResult result = ingestService.submitQqOneBot(principal.userId(), event);
            sendReply(session, buildAck("ok", 0, result, event.echo()));
        } catch (BizException ex) {
            sendReply(session, buildError(ex.getCode(), ex.getMessage(), event.echo()));
        }
    }

    private void sendReply(WebSocketSession session, Object body) throws IOException {
        if (session.isOpen()) {
            session.sendMessage(new TextMessage(objectMapper.writeValueAsString(body)));
        }
    }

    private static Map<String, Object> buildAck(String status, int retcode, Object data, String echo) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", status);
        map.put("retcode", retcode);
        map.put("data", data);
        if (echo != null) {
            map.put("echo", echo);
        }
        return map;
    }

    private static Map<String, Object> buildError(String code, String message, String echo) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("status", "failed");
        map.put("retcode", 1403);
        map.put("code", code);
        map.put("message", message);
        if (echo != null) {
            map.put("echo", echo);
        }
        return map;
    }

    private static AuthPrincipal extractPrincipal(WebSocketSession session) {
        if (session.getPrincipal() instanceof Authentication auth
                && auth.getPrincipal() instanceof AuthPrincipal p) {
            return p;
        }
        return null;
    }
}
