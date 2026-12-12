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
import java.util.concurrent.atomic.AtomicInteger;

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

    /** 登录状态：页面登录入口与状态卡直接展示这四个值 */
    public static final String STATE_DISCONNECTED = "DISCONNECTED";
    public static final String STATE_CONNECTING = "CONNECTING";
    public static final String STATE_ONLINE = "ONLINE";
    public static final String STATE_FAILED = "FAILED";

    private final IngestProperties properties;
    private final QqOfficialCredentials credentials;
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
    /** 连接代次：切换凭据/退出登录后，旧的退避任务与旧 socket 的帧全部作废 */
    private final AtomicInteger generation = new AtomicInteger();

    private volatile boolean running;
    private volatile WebSocket socket;
    private volatile String sessionId;
    private volatile Long lastSeq;
    private volatile int reconnectAttempt;
    private volatile ScheduledFuture<?> heartbeatTask;
    private volatile ScheduledFuture<?> helloTimeoutTask;

    /** 事件归属用户：页面登录者优先，其次才是 YML 的 bind-user-id / bind-phone */
    private volatile UUID ownerUserId;
    private volatile String state = STATE_DISCONNECTED;
    private volatile String botName;
    private volatile String lastError;

    public QqOfficialGatewayClient(IngestProperties properties,
                                   QqOfficialCredentials credentials,
                                   IngestApplicationService ingestService,
                                   QqOfficialApiClient apiClient,
                                   ObjectMapper objectMapper) {
        this.properties = properties;
        this.credentials = credentials;
        this.ingestService = ingestService;
        this.apiClient = apiClient;
        this.objectMapper = objectMapper;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void start() {
        if (running) {
            log.info("QQ 官方网关已在连接中（页面登录已生效），跳过 YML 自动连接");
            return;
        }
        IngestProperties.QqOfficial cfg = properties.getQqOfficial();
        if (!cfg.isGatewayEnabled()) {
            log.info("QQ 官方网关客户端未启用（glean.ingest.qq-official.gateway-enabled=false）");
            return;
        }
        if (!credentials.isConfigured()) {
            log.warn("QQ 官方网关未连接：缺少 glean.ingest.qq-official.app-id / app-secret");
            return;
        }
        log.info("QQ 官方自动回复：{}", isBlank(cfg.getAutoReply())
                ? "未配置（glean.ingest.qq-official.auto-reply 为空）"
                : "「" + cfg.getAutoReply().trim() + "」");
        begin();
    }

    /**
     * 页面登录：立刻用新凭据重连（会先断开旧连接）。
     *
     * <p>调用方负责校验凭据与持久化；这里只负责连接与状态流转。
     */
    public synchronized void connectFor(UUID userId, String appId, String appSecret) {
        log.info("页面登录：切换 QQ 官方机器人凭据并重连 appId={}", maskAppId(appId));
        stopConnection();
        credentials.apply(appId, appSecret);
        apiClient.invalidateToken();
        ownerUserId = userId;
        lastError = null;
        begin();
    }

    /**
     * 手动重连：沿用当前生效的凭据与归属用户（页面登录或环境变量），只重置连接状态。
     *
     * @return 是否有可用凭据并发起重连
     */
    public synchronized boolean reconnect() {
        if (!credentials.isConfigured()) {
            return false;
        }
        log.info("手动重连：重置 QQ 官方网关连接 appId={}", maskAppId(credentials.appId()));
        stopConnection();
        lastError = null;
        begin();
        return true;
    }

    /** 页面退出登录：断开连接并清空运行时凭据 */
    public synchronized void disconnect() {
        log.info("页面退出登录：断开 QQ 官方网关");
        UUID userId = ownerUserId;
        stopConnection();
        credentials.clear();
        apiClient.invalidateToken();
        ownerUserId = null;
        botName = null;
        lastError = null;
        state = STATE_DISCONNECTED;
        if (userId != null) {
            markDisconnected(userId, "已退出登录");
        }
    }

    public String state() {
        return state;
    }

    public String botName() {
        return botName;
    }

    public String lastError() {
        return lastError;
    }

    public boolean isRunning() {
        return running;
    }

    @PreDestroy
    public void stop() {
        stopConnection();
        scheduler.shutdownNow();
    }

    private void begin() {
        running = true;
        state = STATE_CONNECTING;
        reconnectPending.set(false);
        reconnectAttempt = 0;
        int gen = generation.incrementAndGet();
        // 不阻塞应用启动
        scheduler.schedule(() -> connect(gen), 0, TimeUnit.SECONDS);
    }

    /** 断开当前连接但不改凭据；供登录切换与退出复用 */
    private void stopConnection() {
        running = false;
        reconnectPending.set(false);
        // 让所有在途的重连任务与旧 socket 的帧失效
        generation.incrementAndGet();
        cancelHeartbeat();
        cancel(helloTimeoutTask);
        WebSocket ws = socket;
        socket = null;
        sessionId = null;
        lastSeq = null;
        if (ws != null) {
            try {
                ws.abort();
            } catch (RuntimeException ignored) {
                // 关闭阶段的异常没有处理价值
            }
        }
    }

    /** 事件归属用户：页面登录者优先 */
    private UUID ownerUserId() {
        UUID bound = ownerUserId;
        if (bound != null) {
            return bound;
        }
        return ingestService.resolveQqOfficialUserId();
    }

    // ===== 连接与重连 =====

    private void connect(int gen) {
        if (!running || gen != generation.get()) {
            return;
        }
        reconnectPending.set(false);
        String url = gatewayUrl();
        try {
            // 提前换 token：失败就不必建连接（也把错误暴露在这一步）
            apiClient.accessToken();
            WebSocket ws = httpClient.newWebSocketBuilder()
                    .connectTimeout(Duration.ofSeconds(15))
                    .buildAsync(URI.create(url), new GatewayListener(gen))
                    .get(20, TimeUnit.SECONDS);
            if (gen != generation.get()) {
                // 连接建立期间凭据被切换/退出：丢弃这条迟到的连接
                ws.abort();
                return;
            }
            this.socket = ws;
            scheduleHelloTimeout(gen);
            log.info("已连接 QQ 官方网关 {}（等待 Hello）", url);
        } catch (Exception e) {
            scheduleReconnect(gen, "连接失败: " + rootMessage(e));
        }
    }

    /**
     * 兜底：握手成功但迟迟收不到 Hello（代理吞帧、路由异常）时主动重连，
     * 否则会静默停在「等待 Hello」。
     */
    private void scheduleHelloTimeout(int gen) {
        cancel(helloTimeoutTask);
        helloTimeoutTask = scheduler.schedule(() -> {
            if (!running || gen != generation.get() || sessionId != null) {
                return;
            }
            log.warn("QQ 官方网关 10s 内未收到 Hello，主动重连");
            dropAndReconnect(gen, "等待 Hello 超时");
        }, 10, TimeUnit.SECONDS);
    }

    private void scheduleReconnect(int gen, String reason) {
        if (!running || gen != generation.get()
                || !reconnectPending.compareAndSet(false, true)) {
            return;
        }
        lastError = reason;
        state = STATE_CONNECTING;
        int attempt = ++reconnectAttempt;
        long delay = backoffSeconds(attempt);
        log.warn("QQ 官方网关 {}s 后重连（第 {} 次）：{}", delay, attempt, reason);
        scheduler.schedule(() -> connect(gen), delay, TimeUnit.SECONDS);
    }

    private void dropAndReconnect(int gen, String reason) {
        if (gen != generation.get()) {
            return;
        }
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
        scheduleReconnect(gen, reason);
    }

    private String gatewayUrl() {
        String configured = properties.getQqOfficial().getGatewayUrl();
        return isBlank(configured) ? "wss://api.bot.qq.com/websocket" : configured.trim();
    }

    // ===== 帧处理 =====

    private void handleFrame(String text, int gen) {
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
            case 10 -> onHello(text, gen);
            case 0 -> onDispatch(text, frame);
            case 7 -> {
                log.info("QQ 官方网关要求重连");
                dropAndReconnect(gen, "服务端要求重连");
            }
            case 9 -> {
                log.warn("QQ 官方网关会话无效，清空 session 后重新鉴权");
                sessionId = null;
                lastSeq = null;
                dropAndReconnect(gen, "会话无效");
            }
            default -> {
                // 11 Heartbeat ACK / 12 HTTP Callback ACK 等无需处理
            }
        }
    }

    private void onHello(String text, int gen) {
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
            dropAndReconnect(gen, "access_token 不可用");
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
            String username = "unknown";
            try {
                ReadyFrame ready = objectMapper.readValue(text, ReadyFrame.class);
                sessionId = ready == null || ready.d() == null ? null : ready.d().sessionId();
                reconnectAttempt = 0;
                username = ready == null || ready.d() == null || ready.d().user() == null
                        ? "unknown" : ready.d().user().username();
                log.info("QQ 官方网关已就绪 bot={} session={}", username, sessionId);
            } catch (RuntimeException e) {
                log.warn("QQ 官方网关 READY 解析失败：{}", rootMessage(e));
            }
            cancel(helloTimeoutTask);
            botName = username;
            lastError = null;
            state = STATE_ONLINE;
            markConnected();
            return;
        }
        if ("RESUMED".equalsIgnoreCase(eventType)) {
            reconnectAttempt = 0;
            cancel(helloTimeoutTask);
            log.info("QQ 官方网关会话已恢复 session={}", sessionId);
            lastError = null;
            state = STATE_ONLINE;
            markConnected();
            return;
        }
        if (!frame.isMessageEvent()) {
            log.debug("忽略非消息事件 t={}", eventType);
            return;
        }
        try {
            UUID userId = ownerUserId();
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
            ingestService.markSourceConnected(ownerUserId(), SourceType.QQ_OFFICIAL);
        } catch (RuntimeException e) {
            log.debug("记录 QQ 官方连接状态失败（可稍后随消息补上）：{}", e.getMessage());
        }
    }

    private void markDisconnected(String note) {
        UUID userId = ownerUserId;
        if (userId == null) {
            return;
        }
        markDisconnected(userId, note);
    }

    private void markDisconnected(UUID userId, String note) {
        try {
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

    /** 日志用：AppID 只露前 4 位 */
    static String maskAppId(String appId) {
        if (appId == null || appId.isBlank()) {
            return "****";
        }
        String trimmed = appId.trim();
        if (trimmed.length() <= 4) {
            return "****";
        }
        return trimmed.substring(0, 4) + "****";
    }

    // ===== WebSocket 监听 =====

    private final class GatewayListener implements WebSocket.Listener {

        private final StringBuilder buffer = new StringBuilder();
        private final int gen;

        private GatewayListener(int gen) {
            this.gen = gen;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            if (gen != generation.get()) {
                // 迟到连接（凭据已切换/退出）：直接关掉，避免抢走当前连接
                webSocket.abort();
                return;
            }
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
                    handleFrame(text, gen);
                } catch (RuntimeException e) {
                    log.warn("QQ 官方网关帧处理异常：{}", rootMessage(e));
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            if (gen != generation.get()) {
                // 旧代次的 socket 关闭：不影响当前连接状态
                return null;
            }
            socket = null;
            cancelHeartbeat();
            cancel(helloTimeoutTask);
            if (!running) {
                // 主动断开（切换凭据 / 退出登录）：状态由调用方设置，这里不再改写
                return null;
            }
            String fatal = FATAL_CLOSE_CODES.get(statusCode);
            if (fatal != null) {
                running = false;
                state = STATE_FAILED;
                lastError = fatal + "（code=" + statusCode + "）";
                log.error("QQ 官方网关关闭且不可重试：{}（code={}）", fatal, statusCode);
                markDisconnected(fatal);
                return null;
            }
            if (invalidatesSession(statusCode)) {
                sessionId = null;
                lastSeq = null;
            }
            markDisconnected("网关已断开");
            scheduleReconnect(gen, "连接关闭 code=" + statusCode
                    + (reason == null || reason.isBlank() ? "" : " reason=" + reason));
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            log.warn("QQ 官方网关异常：{}", rootMessage(error));
            if (running && gen == generation.get()) {
                scheduleReconnect(gen, "WebSocket 异常");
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
