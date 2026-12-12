package com.soothingtech.glean.ingest.gateway;

import com.soothingtech.glean.ingest.config.IngestProperties;
import org.springframework.stereotype.Component;

/**
 * QQ 官方机器人当前生效的凭据（YML 初始值 + 页面登录覆盖）。
 *
 * <p>网关客户端与 OpenAPI 客户端共用这一个持有者，避免「登录后仍拿 YML 的旧 secret 换 token」。
 * 页面登录属于显式操作，允许覆盖 {@code application.yml} 的 app-id / app-secret；
 * 退出登录只清掉页面凭据（{@link #clear()}），进程重启后回到 YML 初始值。
 */
@Component
public class QqOfficialCredentials {

    private volatile String appId;
    private volatile String appSecret;

    public QqOfficialCredentials(IngestProperties properties) {
        apply(properties.getQqOfficial().getAppId(), properties.getQqOfficial().getAppSecret());
    }

    public void apply(String appId, String appSecret) {
        this.appId = trimToNull(appId);
        this.appSecret = trimToNull(appSecret);
    }

    /** 只清运行时凭据；YML 初始值在下一次进程启动时重新载入 */
    public void clear() {
        this.appId = null;
        this.appSecret = null;
    }

    public boolean isConfigured() {
        return appId != null && appSecret != null;
    }

    public String appId() {
        return appId;
    }

    public String appSecret() {
        return appSecret;
    }

    private static String trimToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value.trim();
    }
}
