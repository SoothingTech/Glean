package com.soothingtech.glean.ingest.gateway;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.soothingtech.glean.ingest.api.dto.QqOfficialEventRequest;
import com.soothingtech.glean.ingest.config.IngestProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * QQ 官方机器人 OpenAPI 客户端：access_token 缓存 + 被动回复。
 *
 * <p>被动回复带原消息 {@code msg_id}，不消耗主动消息配额；窗口：单聊 60 分钟/4 次，
 * 群聊 5 分钟/5 次。同一 {@code msg_id + msg_seq} 重复发送会被平台拒绝，天然防重。
 */
@Component
public class QqOfficialApiClient {

    private static final Logger log = LoggerFactory.getLogger(QqOfficialApiClient.class);

    private final IngestProperties properties;
    private final QqOfficialCredentials credentials;
    private final ObjectMapper objectMapper;
    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(10))
            .build();

    private volatile String accessToken;
    private volatile long accessTokenExpiresAt;
    /** token 对应的 appId：页面登录换凭据后缓存必须失效 */
    private volatile String accessTokenAppId;

    public QqOfficialApiClient(IngestProperties properties,
                               QqOfficialCredentials credentials,
                               ObjectMapper objectMapper) {
        this.properties = properties;
        this.credentials = credentials;
        this.objectMapper = objectMapper;
    }

    /** 页面登录/退出后清空 token 缓存 */
    public synchronized void invalidateToken() {
        accessToken = null;
        accessTokenExpiresAt = 0;
        accessTokenAppId = null;
    }

    /**
     * 登录前校验凭据：直接用传入的 AppID/AppSecret 换一次 token。
     *
     * <p>成功即写入缓存；平台返回业务错误时抛 {@link IllegalStateException}（消息含平台 code/message），
     * 网络不可达等 IO 异常原样抛出，由调用方决定是阻断还是仅告警。
     */
    public synchronized String verifyCredentials(String appId, String appSecret) throws Exception {
        String token = requestToken(appId, appSecret);
        accessToken = token;
        accessTokenAppId = appId;
        return token;
    }
    /** 取 access_token；缓存失效前 60 秒自动刷新 */
    public synchronized String accessToken() throws Exception {
        if (!credentials.isConfigured()) {
            throw new IllegalStateException("未登录：缺少 QQ 官方机器人 AppID / AppSecret");
        }
        String appId = credentials.appId();
        String appSecret = credentials.appSecret();
        long now = System.currentTimeMillis();
        if (accessToken != null && appId.equals(accessTokenAppId) && now + 60_000 < accessTokenExpiresAt) {
            return accessToken;
        }
        String token = requestToken(appId, appSecret);
        accessTokenAppId = appId;
        return token;
    }

    /** 换 token 并写入过期时间；返回 access_token 本体 */
    private String requestToken(String appId, String appSecret) throws Exception {
        long now = System.currentTimeMillis();
        String apiBase = properties.getQqOfficial().getApiBase();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("appId", appId);
        body.put("clientSecret", appSecret);
        HttpRequest request = HttpRequest.newBuilder(
                        URI.create(trimTrailingSlash(apiBase) + "/app/getAppAccessToken"))
                .timeout(Duration.ofSeconds(10))
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString(
                        objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                .build();
        HttpResponse<String> response = httpClient.send(
                request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        TokenResponse token = objectMapper.readValue(response.body(), TokenResponse.class);
        if (token == null || token.accessToken() == null || token.accessToken().isBlank()) {
            String detail = token == null ? response.body() : token.code() + " " + token.message();
            throw new IllegalStateException("获取 access_token 失败: " + detail);
        }
        long expiresSeconds = 7200L;
        if (token.expiresIn() != null && !token.expiresIn().isBlank()) {
            try {
                expiresSeconds = Long.parseLong(token.expiresIn().trim());
            } catch (NumberFormatException ignored) {
                // 平台偶尔返回非数字，按默认 2 小时处理
            }
        }
        accessTokenExpiresAt = now + expiresSeconds * 1000;
        return token.accessToken();
    }

    /** 被动回复一条纯文本；返回是否发送成功 */
    public boolean reply(QqOfficialEventRequest event, String content) {
        if (event == null || content == null || content.isBlank()) {
            return false;
        }
        String path = replyPath(event);
        if (path == null) {
            log.warn("QQ 官方回复跳过：事件缺少 openid t={}", event.t());
            return false;
        }
        return post(path, replyBody(content, event.resolvedMessageId()));
    }

    private boolean post(String path, Map<String, Object> body) {
        String base = trimTrailingSlash(properties.getQqOfficial().getApiBase());
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                String token = accessToken();
                HttpRequest request = HttpRequest.newBuilder(URI.create(base + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json")
                        .header("Authorization", "QQBot " + token)
                        .POST(HttpRequest.BodyPublishers.ofString(
                                objectMapper.writeValueAsString(body), StandardCharsets.UTF_8))
                        .build();
                HttpResponse<String> response = httpClient.send(
                        request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
                if (response.statusCode() == 401 && attempt == 0) {
                    // token 被提前失效：清缓存重取一次
                    invalidateToken();
                    continue;
                }
                if (response.statusCode() / 100 == 2) {
                    log.info("QQ 官方已回复「{}」{}", body.get("content"), response.body());
                    return true;
                }
                log.warn("QQ 官方回复失败 http={} body={}", response.statusCode(), response.body());
                return false;
            } catch (Exception e) {
                log.warn("QQ 官方回复异常：{}", rootMessage(e));
                return false;
            }
        }
        return false;
    }

    /** 单聊走 /v2/users/{openid}/messages，群聊走 /v2/groups/{openid}/messages */
    static String replyPath(QqOfficialEventRequest event) {
        if (event == null) {
            return null;
        }
        if (event.isGroupEvent()) {
            String groupOpenid = event.resolvedGroupOpenid();
            return groupOpenid == null ? null : "/v2/groups/" + groupOpenid + "/messages";
        }
        String userOpenid = event.resolvedUserOpenid();
        return userOpenid == null ? null : "/v2/users/" + userOpenid + "/messages";
    }

    /** msg_type=0 纯文本；带 msg_id 即为被动回复 */
    static Map<String, Object> replyBody(String content, String msgId) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("content", content);
        body.put("msg_type", 0);
        if (msgId != null && !msgId.isBlank()) {
            body.put("msg_id", msgId);
            body.put("msg_seq", 1);
        }
        return body;
    }

    private static String trimTrailingSlash(String url) {
        if (url == null || url.isBlank()) {
            return "https://api.bot.qq.com";
        }
        String trimmed = url.trim();
        return trimmed.endsWith("/") ? trimmed.substring(0, trimmed.length() - 1) : trimmed;
    }

    private static String rootMessage(Throwable e) {
        Throwable current = e;
        while (current.getCause() != null && current.getCause() != current) {
            current = current.getCause();
        }
        return current.getClass().getSimpleName() + ": " + current.getMessage();
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    record TokenResponse(@JsonAlias("access_token") String accessToken,
                         @JsonAlias("expires_in") String expiresIn,
                         Integer code,
                         String message) {
    }
}
