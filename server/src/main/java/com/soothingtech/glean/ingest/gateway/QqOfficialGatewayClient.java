package com.soothingtech.glean.ingest.gateway;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.soothingtech.glean.common.BizException;
import com.soothingtech.glean.ingest.api.dto.QqOfficialEventRequest;
import com.soothingtech.glean.ingest.app.IngestApplicationService;
import com.soothingtech.glean.ingest.config.IngestProperties;
import com.soothingtech.glean.ingest.domain.SourceType;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * QQ 开放平台 Gateway 出站客户端（方案 B：Glean 自己消费事件，不依赖 DSH 转发）。
 *
 * <p>协议要点（官方 API v2）：
 * <ul>
 *   <li>先用 AppID/AppSecret 换 access_token（有效期约 2 小时，提前刷新）</li>
 *   <li>连 Gateway 后收到 {@code op=10 Hello}，取心跳间隔</li>
 *   <li>发 {@code op=2 Identify}（token 格式 {@code "QQBot {accessToken}"}）</li>
 *   <li>按周期发 {@code op=1} 心跳，携带最新 {@code s}</li>
 *   <li>断线后优先 {@code op=6 Resume}（带 session_id + seq）；会话失效再重新 Identify</li>
 * </ul>
 *
 * <p><b>同一 shard 只能有一个消费者</b>：启用本客户端前，必须停掉其它占着
 * {@code shard [0,1]} 的进程（例如 DSH 的 QQ 通道），否则事件归属不确定。
 */
@Component
public class QqOfficialGatewayClient {

    private static final Logger log = LoggerFactory.getLogger(QqOfficialGatewayClient.class);

    private static final int DEFAULT_INTENTS = 1 << 25;
    private static final long DEFAULT_HEARTBEAT_MS = 45_000L;
    private static final long MAX_BACKOFF_SECONDS = 30L;
    private static final Map<Integer, String> FATAL_CLOSE_CODES = Map.of(
            4914, "机器人已下架",
            4915, "机器人已被封禁");

    private final IngestProperties properties;
    private final IngestApplicationService ingestService;
    private final QqOfficialApiClient apiClient;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();
    private final ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "qq-official-gateway");
        thread.setDaemon(true);
        return thread;
    });

    private final AtomicBoolean reconnectPending = new AtomicBoolean(false);

    private volatile boolean running;
    private volatile WebSocket socket;
    private volatile String sessionId;
    private volatile Long lastSeq;
    private volatile int reconnectAttempt;
    private volatile ScheduledFuture<?> heartbeatTask;
    private volatile ScheduledFuture<?> helloTimeoutTask;

    public QqOfficialGatewayClient(IngestProperties properties,
                                   IngestApplicationService ingestService,
                                   QqOfficialApiClient apiClient,
                                   ObjectMapper objectMapper) {
        this.properties = properties;
        this.ingestService = ingestService;
        this.apiClient = apiClient;
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        IngestProperties.QqOfficial cfg = properties.getQqOfficial();
        if (!cfg.isGatewayEnabled()) {
            log.info("QQ 官方网关客户端未启用（glean.ingest.qq-official.gateway-enabled=false）");
            return;
        }
        if (isBlank(cfg.getAppId()) || isBlank(cfg.getAppSecret())) {
            log.warn("QQ 官方网关未连接：缺少 glean.ingest.qq-official.app-id / app-secret");
            return;
        }
        running = true;
        log.info("QQ 官方自动回复：{}", isBlank(cfg.getAutoReply())
                ? "未配置（glean.ingest.qq-official.auto-reply 为空）"
                : "「" + cfg.getAutoReply().trim() + "」");
        // 不阻塞应用启动
        scheduler.schedule(this::connect, 0, TimeUnit.SECONDS);
    }

    @PreDestroy
    public void stop() {
        running = false;
        cancelHeartbeat();
        WebSocket ws = socket;
        socket = null;
        if (ws != null) {
            try {
                ws.abort();
            } catch (RuntimeException ignored) {
                // 关闭阶段的异常没有处理价值
            }
        }
        scheduler.shutdownNow();
    }

    // ===== 连接与重连 =====

    private void connect() {
        if (!running) {
            return;
        }
        reconnectPending.set(false);
        String url = gatewayUrl();
        try {
            // 提前换 token：失败就不必建连接（也把错误暴露在这一步）
            apiClient.accessToken();
            WebSocket ws = httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(15))
                    .buildAsync(URI.create(url), new GatewayListener())
                    .get(20, TimeUnit.SECONDS);
            this.socket = ws;
            scheduleHelloTimeout();
            log.info("已连接 QQ 官方网关 {}（等待 Hello）", url);
        } catch (Exception e) {
            scheduleReconnect("连接失败: " + rootMessage(e));
        }
    }

    /**
     * 兜底：握手成功但迟迟收不到 Hello（代理吞帧、路由异常）时主动重连，
     * 否则会静默停在「等待 Hello」。
     */
    private void scheduleHelloTimeout() {
        cancel(helloTimeoutTask);
        helloTimeoutTask = scheduler.schedule(() -> {
            if (!running || sessionId != null) {
                return;
            }
            log.warn("QQ 官方网关 10s 内未收到 Hello，主动重连");
            dropAndReconnect("等待 Hello 超时");
        }, 10, TimeUnit.SECONDS);
    }

    private void scheduleReconnect(String reason) {
        if (!running || !reconnectPending.compareAndSet(false, true)) {
            return;
        }
        int attempt = ++reconnectAttempt;
        long delay = backoffSeconds(attempt);
        log.warn("QQ 官方网关 {}s 后重连（第 {} 次）：{}", delay, attempt, reason);
        scheduler.schedule(this::connect, delay, TimeUnit.SECONDS);
    }

    private void dropAndReconnect(String reason) {
        WebSocket ws = socket;
        socket = null;
        cancelHeartbeat();
        cancel(helloTimeoutTask);
        if (ws != null) {
            try {
                ws.abort();
            } catch (RuntimeException ignored) {
                // abort 触发的 onClose 会再走一次重连，已由 reconnectPending 去重
            }
        }
        scheduleReconnect(reason);
    }

    private String gatewayUrl() {
        String configured = properties.getQqOfficial().getGatewayUrl();
        return isBlank(configured) ? "wss://api.bot.qq.com/websocket" : configured.trim();
    }

    // ===== 帧处理 =====

    private void handleFrame(String text) {
        QqOfficialEventRequest frame;
        try {
            frame = objectMapper.readValue(text, QqOfficialEventRequest.class);
        } catch (RuntimeException e) {
            log.warn("QQ 官方网关帧解析失败，已忽略：{}", rootMessage(e));
            return;
        }
        if (frame.s() != null) {
            lastSeq = frame.s();
        }
        Integer op = frame.op();
        if (op == null) {
            return;
        }
        switch (op) {
            case 10 -> onHello(text);
            case 0 -> onDispatch(text, frame);
            case 7 -> {
                log.info("QQ 官方网关要求重连");
                dropAndReconnect("服务端要求重连");
            }
            case 9 -> {
                log.warn("QQ 官方网关会话无效，清空 session 后重新鉴权");
                sessionId = null;
                lastSeq = null;
                dropAndReconnect("会话无效");
            }
            default -> {
                // 11 Heartbeat ACK / 12 HTTP Callback ACK 等无需处理
            }
        }
    }

    private void onHello(String text) {
        Long interval = null;
        try {
            HelloFrame hello = objectMapper.readValue(text, HelloFrame.class);
            if (hello != null && hello.d() != null) {
                interval = hello.d().heartbeatInterval();
            }
        } catch (RuntimeException e) {
            log.warn("QQ 官方网关 Hello 解析失败，使用默认心跳间隔：{}", rootMessage(e));
        }
        long heartbeatMs = interval == null || interval <= 0 ? DEFAULT_HEARTBEAT_MS : interval;
        cancel(helloTimeoutTask);
        startHeartbeat(heartbeatMs);
        boolean resuming = sessionId != null && lastSeq != null;
        String token;
        try {
            token = apiClient.accessToken();
        } catch (Exception e) {
            log.warn("QQ 官方网关换 token 失败，稍后重连：{}", rootMessage(e));
            dropAndReconnect("access_token 不可用");
            return;
        }
        log.info("收到 Hello（心跳 {}ms），发送 {}", heartbeatMs, resuming ? "Resume" : "Identify");
        if (resuming) {
            send(objectMapper.writeValueAsString(resumeFrame(token, sessionId, lastSeq)));
        } else {
            send(objectMapper.writeValueAsString(identifyFrame(token, intents())));
        }
    }

    private void onDispatch(String text, QqOfficialEventRequest frame) {
        String eventType = frame.t();
        if ("READY".equalsIgnoreCase(eventType)) {
            try {
                ReadyFrame ready = objectMapper.readValue(text, ReadyFrame.class);
                sessionId = ready == null || ready.d() == null ? null : ready.d().sessionId();
                reconnectAttempt = 0;
                String username = ready == null || ready.d() == null || ready.d().user() == null
                        ? "unknown" : ready.d().user().username();
                log.info("QQ 官方网关已就绪 bot={} session={}", username, sessionId);
            } catch (RuntimeException e) {
                log.warn("QQ 官方网关 READY 解析失败：{}", rootMessage(e));
            }
            cancel(helloTimeoutTask);
            markConnected();
            return;
        }
        if ("RESUMED".equalsIgnoreCase(eventType)) {
            reconnectAttempt = 0;
            cancel(helloTimeoutTask);
            log.info("QQ 官方网关会话已恢复 session={}", sessionId);
            markConnected();
            return;
        }
        if (!frame.isMessageEvent()) {
            log.debug("忽略非消息事件 t={}", eventType);
            return;
        }
        try {
            UUID userId = ingestService.resolveQqOfficialUserId();
            ingestService.submitQqOfficial(userId, frame);
        } catch (BizException e) {
            log.warn("QQ 官方消息未入库 code={} message={}", e.getCode(), e.getMessage());
        } catch (RuntimeException e) {
            // 单条消息失败不能断开整条连接
            log.warn("QQ 官方消息处理异常 t={}", eventType, e);
        }
        scheduleAutoReply(frame);
    }

    /** 固定的自动回复（glean.ingest.qq-official.auto-reply），空值表示不回复 */
    private void scheduleAutoReply(QqOfficialEventRequest frame) {
        String reply = properties.getQqOfficial().getAutoReply();
        if (isBlank(reply)) {
            return;
        }
        // 回复是 HTTP 调用，放到调度线程，避免阻塞帧处理与心跳
        scheduler.execute(() -> apiClient.reply(frame, reply.trim()));
    }

    // ===== 心跳 / 发送 =====

    private void startHeartbeat(long intervalMs) {
        cancelHeartbeat();
        heartbeatTask = scheduler.scheduleAtFixedRate(
                () -> send(objectMapper.writeValueAsString(heartbeatFrame(lastSeq))),
                intervalMs, intervalMs, TimeUnit.MILLISECONDS);
    }

    private void cancelHeartbeat() {
        cancel(heartbeatTask);
        heartbeatTask = null;
    }

    private static void cancel(ScheduledFuture<?> task) {
        if (task != null) {
            task.cancel(false);
        }
    }

    private void send(String json) {
        WebSocket ws = socket;
        if (ws == null || ws.isOutputClosed()) {
            log.debug("QQ 官方网关发送跳过：socket 未就绪或已关闭");
            return;
        }
        try {
            // 不 join：onText 回调里阻塞等待发送完成有死锁风险
            ws.sendText(json, true).whenComplete((ignored, error) -> {
                if (error != null) {
                    log.debug("QQ 官方网关发送失败：{}", rootMessage(error));
                }
            });
        } catch (RuntimeException e) {
            log.debug("QQ 官方网关发送异常：{}", rootMessage(e));
        }
    }

    // ===== access_token 由 QqOfficialApiClient 统一管理 =====

    private int intents() {
        int configured = properties.getQqOfficial().getIntents();
        return configured == 0 ? DEFAULT_INTENTS : configured;
    }

    private void markConnected() {
        try {
            UUID userId = ingestService.resolveQqOfficialUserId();
            ingestService.markSourceConnected(userId, SourceType.QQ_OFFICIAL);
        } catch (RuntimeException e) {
            log.debug("记录 QQ 官方连接状态失败（可稍后随消息补上）：{}", e.getMessage());
        }
    }

    private void markDisconnected(String note) {
        try {
            UUID userId = ingestService.resolveQqOfficialUserId();
            ingestService.markSourceDisconnected(userId, SourceType.QQ_OFFICIAL, note);
        } catch (RuntimeException ignored) {
            // 未绑定用户时无需记录
        }
    }

    // ===== 帧构造（包内可见，便于单测） =====

    static Map<String, Object> identifyFrame(String accessToken, int intents) {
        Map<String, Object> props = new LinkedHashMap<>();
        props.put("$os", System.getProperty("os.name", "unknown"));
        props.put("$browser", "glean-server");
        props.put("$device", "glean-server");
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", "QQBot " + accessToken);
        data.put("intents", intents);
        data.put("shard", List.of(0, 1));
        data.put("properties", props);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("op", 2);
        frame.put("d", data);
        return frame;
    }

    static Map<String, Object> resumeFrame(String accessToken, String sessionId, long seq) {
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("token", "QQBot " + accessToken);
        data.put("session_id", sessionId);
        data.put("seq", seq);
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("op", 6);
        frame.put("d", data);
        return frame;
    }

    static Map<String, Object> heartbeatFrame(Long seq) {
        Map<String, Object> frame = new LinkedHashMap<>();
        frame.put("op", 1);
        frame.put("d", seq);
        return frame;
    }

    /** 1, 2, 4, 8, 16, 30... */
    static long backoffSeconds(int attempt) {
        int shift = Math.min(Math.max(attempt - 1, 0), 5);
        return Math.min(MAX_BACKOFF_SECONDS, 1L << shift);
    }

    /** 4006/4007/4009 表示会话失效，必须重新 Identify 而不是 Resume */
    static boolean invalidatesSession(int closeCode) {
        return closeCode == 4006 || closeCode == 4007 || closeCode == 4009;
    }

    private static String rootMessage(Throwable e) {
        Throwable current = e;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getClass().getSimpleName() + ": " + current.getMessage();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    // ===== WebSocket 监听 =====

    private final class GatewayListener implements WebSocket.Listener {

        private final StringBuilder buffer = new StringBuilder();

        @Override
        public void onOpen(WebSocket webSocket) {
            // 关键：先登记 socket 再放行帧读取。Hello 可能在 buildAsync().get() 返回前就到达，
            // 若等到外层 connect() 赋值，onHello 里的 send() 会看到 null 而静默丢弃 Identify。
            socket = webSocket;
            log.info("QQ 官方网关 WebSocket 已打开");
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket webSocket, CharSequence data, boolean last) {
            buffer.append(data);
            if (last) {
                String text = buffer.toString();
                buffer.setLength(0);
                try {
                    handleFrame(text);
                } catch (RuntimeException e) {
                    log.warn("QQ 官方网关帧处理异常：{}", rootMessage(e));
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            socket = null;
            cancelHeartbeat();
            cancel(helloTimeoutTask);
            String fatal = FATAL_CLOSE_CODES.get(statusCode);
            if (fatal != null) {
                running = false;
                log.error("QQ 官方网关关闭且不可重试：{}（code={}）", fatal, statusCode);
                markDisconnected(fatal);
                return null;
            }
            if (invalidatesSession(statusCode)) {
                sessionId = null;
                lastSeq = null;
            }
            markDisconnected("网关已断开");
            scheduleReconnect("连接关闭 code=" + statusCode + (reason == null || reason.isBlank() ? "" : " reason=" + reason));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.warn("QQ 官方网关异常：{}", rootMessage(error));
            if (running) {
                scheduleReconnect("WebSocket 异常");
            }
        }
    }

    // ===== 内部帧结构 =====

    @JsonIgnoreProperties(ignoreUnknown = true)
    record HelloFrame(Integer op, HelloData d) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record HelloData(@JsonAlias("heartbeat_interval") Long heartbeatInterval) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ReadyFrame(Integer op, ReadyData d) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record ReadyData(@JsonAlias("session_id") String sessionId, BotUser user) {
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record BotUser(String username) {
    }
}
