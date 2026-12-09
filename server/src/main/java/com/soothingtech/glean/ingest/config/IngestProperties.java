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
