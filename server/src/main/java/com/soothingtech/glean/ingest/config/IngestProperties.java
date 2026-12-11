package com.soothingtech.glean.ingest.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 采集接入模块配置（对齐 5.9 系统配置策略）。
 */
@ConfigurationProperties(prefix = "glean.ingest")
public class IngestProperties {

    private boolean prefilterEnabled = true;
    private int maxAttachmentMb = 10;
    private int maxAudioMb = 20;
    private int dedupWindowMinutes = 5;
    private int retentionDays = 180;
    private int rateLimitPerMinute = 120;
    private Storage storage = new Storage();
    private Bot bot = new Bot();
    private QqOfficial qqOfficial = new QqOfficial();

    public boolean isPrefilterEnabled() {
        return prefilterEnabled;
    }

    public void setPrefilterEnabled(boolean prefilterEnabled) {
        this.prefilterEnabled = prefilterEnabled;
    }

    public int getMaxAttachmentMb() {
        return maxAttachmentMb;
    }

    public void setMaxAttachmentMb(int maxAttachmentMb) {
        this.maxAttachmentMb = maxAttachmentMb;
    }

    public int getMaxAudioMb() {
        return maxAudioMb;
    }

    public void setMaxAudioMb(int maxAudioMb) {
        this.maxAudioMb = maxAudioMb;
    }

    public int getDedupWindowMinutes() {
        return dedupWindowMinutes;
    }

    public void setDedupWindowMinutes(int dedupWindowMinutes) {
        this.dedupWindowMinutes = dedupWindowMinutes;
    }

    public int getRetentionDays() {
        return retentionDays;
    }

    public void setRetentionDays(int retentionDays) {
        this.retentionDays = retentionDays;
    }

    public int getRateLimitPerMinute() {
        return rateLimitPerMinute;
    }

    public void setRateLimitPerMinute(int rateLimitPerMinute) {
        this.rateLimitPerMinute = rateLimitPerMinute;
    }

    public Storage getStorage() {
        return storage;
    }

    public void setStorage(Storage storage) {
        this.storage = storage;
    }

    public Bot getBot() {
        return bot;
    }

    public void setBot(Bot bot) {
        this.bot = bot;
    }

    public QqOfficial getQqOfficial() {
        return qqOfficial;
    }

    public void setQqOfficial(QqOfficial qqOfficial) {
        this.qqOfficial = qqOfficial;
    }

    /**
     * QQ 官方机器人转发入口配置。
     *
     * <p>本项目不直接连 Gateway，事件由 DSH 等桥接进程转发到
     * {@code POST /api/v1/ingest/bot/qq-official}；回调鉴权复用
     * {@code glean.ingest.bot.webhook-secret}（请求头 X-Glean-Bot-Secret）。
     */
    public static class QqOfficial {
        /** 是否启用转发入口；关闭时仍会入库，但可在网关/反代层直接拒绝 */
        private boolean enabled = false;

        /** 是否由本服务主动连 Gateway（方案 B）；关闭时只接受桥接进程转发 */
        private boolean gatewayEnabled = false;

        /** OpenAPI 根地址；沙箱/私有部署可覆盖 */
        private String apiBase = "https://api.bot.qq.com";

        /** Gateway 地址；留空使用官方 wss://api.bot.qq.com/websocket */
        private String gatewayUrl = "";

        /** 事件订阅位；默认 1<<25（单聊 + 群@） */
        private int intents = 1 << 25;

        /** 开放平台 AppID，仅用于日志排查与 X-Bot-Appid 头校验 */
        private String appId = "";

        /** 开放平台 AppSecret；本服务不做 Gateway 鉴权，保留字段用于桥接进程读取 */
        private String appSecret = "";

        /** 单用户部署：事件归属的用户 UUID，优先级高于 bind-phone */
        private String bindUserId = "";

        /** 单用户部署：事件归属的用户手机号（开发环境 13800000000） */
        private String bindPhone = "";

        /** 是否校验 X-Bot-Appid 与 appId 一致，防止多机器人串流 */
        private boolean verifyAppId = false;

        /** 收到消息后自动回复的固定文本；空值表示不回复（被动回复，不占主动消息配额） */
        private String autoReply = "";

        public String getAutoReply() {
            return autoReply;
        }

        public void setAutoReply(String autoReply) {
            this.autoReply = autoReply;
        }

        public boolean isEnabled() {
            return enabled;
        }

        public void setEnabled(boolean enabled) {
            this.enabled = enabled;
        }

        public boolean isGatewayEnabled() {
            return gatewayEnabled;
        }

        public void setGatewayEnabled(boolean gatewayEnabled) {
            this.gatewayEnabled = gatewayEnabled;
        }

        public String getApiBase() {
            return apiBase;
        }

        public void setApiBase(String apiBase) {
            this.apiBase = apiBase;
        }

        public String getGatewayUrl() {
            return gatewayUrl;
        }

        public void setGatewayUrl(String gatewayUrl) {
            this.gatewayUrl = gatewayUrl;
        }

        public int getIntents() {
            return intents;
        }

        public void setIntents(int intents) {
            this.intents = intents;
        }

        public String getAppId() {
            return appId;
        }

        public void setAppId(String appId) {
            this.appId = appId;
        }

        public String getAppSecret() {
            return appSecret;
        }

        public void setAppSecret(String appSecret) {
            this.appSecret = appSecret;
        }

        public String getBindUserId() {
            return bindUserId;
        }

        public void setBindUserId(String bindUserId) {
            this.bindUserId = bindUserId;
        }

        public String getBindPhone() {
            return bindPhone;
        }

        public void setBindPhone(String bindPhone) {
            this.bindPhone = bindPhone;
        }

        public boolean isVerifyAppId() {
            return verifyAppId;
        }

        public void setVerifyAppId(boolean verifyAppId) {
            this.verifyAppId = verifyAppId;
        }
    }

    public static class Storage {
        private String type = "local";
        private String localDir = "./data/attachments";
        private String keyId = "dev-aes-k1";
        private String aesKey = "glean-dev-aes-gcm-key-32-bytes!!";

        public String getType() {
            return type;
        }

        public void setType(String type) {
            this.type = type;
        }

        public String getLocalDir() {
            return localDir;
        }

        public void setLocalDir(String localDir) {
            this.localDir = localDir;
        }

        public String getKeyId() {
            return keyId;
        }

        public void setKeyId(String keyId) {
            this.keyId = keyId;
        }

        public String getAesKey() {
            return aesKey;
        }

        public void setAesKey(String aesKey) {
            this.aesKey = aesKey;
        }
    }

    public static class Bot {
        /** 回调共享密钥；留空表示不校验（仅限本地开发） */
        private String webhookSecret = "";

        /** 反向 WebSocket 允许的来源；生产应收敛为具体域名，开发可留 * */
        private String allowedOrigins = "*";

        /**
         * 启动时是否清空所有来源的连接标记。
         * 单实例语义下进程重启必然断连；多实例部署应关闭，避免新实例启动
         * 清掉其它实例上仍然存活的连接。
         */
        private boolean resetConnectionsOnStartup = true;

        public boolean isResetConnectionsOnStartup() {
            return resetConnectionsOnStartup;
        }

        public void setResetConnectionsOnStartup(boolean resetConnectionsOnStartup) {
            this.resetConnectionsOnStartup = resetConnectionsOnStartup;
        }

        public String getWebhookSecret() {
            return webhookSecret;
        }

        public void setWebhookSecret(String webhookSecret) {
            this.webhookSecret = webhookSecret;
        }

        public String getAllowedOrigins() {
            return allowedOrigins;
        }

        public void setAllowedOrigins(String allowedOrigins) {
            this.allowedOrigins = allowedOrigins;
        }
    }
}
