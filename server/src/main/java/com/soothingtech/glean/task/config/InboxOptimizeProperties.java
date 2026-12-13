package com.soothingtech.glean.task.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 待办信箱 AI 自动优化配置（三档模式联动 + 并发限流 + 平衡模式触发阈值）。
 */
@ConfigurationProperties(prefix = "glean.task.optimize")
public class InboxOptimizeProperties {

    /** 提示词版本（对应 classpath:prompts/<version>-system.txt） */
    private String promptVersion = "optimize/v1";

    /** 送入优化模型的最大原文字符数（兼顾多渠道合并长文本） */
    private int maxInputChars = 1500;

    /** 异步线程池核心线程数 */
    private int corePoolSize = 2;

    /** 异步线程池最大线程数 */
    private int maxPoolSize = 4;

    /** 异步队列容量 */
    private int queueCapacity = 100;

    /** 单用户并发在途 LLM 请求上限，避免批量触发打爆个人 API Key 限流 */
    private int perUserMaxConcurrency = 2;

    /** 批量优化单次请求上限 */
    private int batchMaxItems = 50;

    /** 僵死 PENDING 状态自动恢复阈值（秒） */
    private long stalePendingSeconds = 180;

    /** 僵死 PENDING 自愈定时扫描开关（测试可关闭或缩短） */
    private boolean recoveryEnabled = true;

    /** 平衡模式触发参数 */
    private Balanced balanced = new Balanced();

    public static class Balanced {
        /** 即将自动入程（B1）无条件先走 AI 精修标题后再写入日程（默认 true） */
        private boolean refineAllAutoConfirm = true;

        /** B1 即将自动入程标题触发精修的长度门槛（仅 refineAllAutoConfirm=false 时生效） */
        private int autoConfirmTitleMinChars = 12;

        /** B5 普通收件箱待办标题被视为冗长/需精修的长度门槛 */
        private int inboxTitleVerboseChars = 20;

        /** B6 多渠道合并长文本触发门槛（拼接后码位数） */
        private int mergedMinChars = 80;

        public boolean isRefineAllAutoConfirm() {
            return refineAllAutoConfirm;
        }

        public void setRefineAllAutoConfirm(boolean refineAllAutoConfirm) {
            this.refineAllAutoConfirm = refineAllAutoConfirm;
        }

        public int getAutoConfirmTitleMinChars() {
            return autoConfirmTitleMinChars;
        }

        public void setAutoConfirmTitleMinChars(int autoConfirmTitleMinChars) {
            this.autoConfirmTitleMinChars = autoConfirmTitleMinChars;
        }

        public int getInboxTitleVerboseChars() {
            return inboxTitleVerboseChars;
        }

        public void setInboxTitleVerboseChars(int inboxTitleVerboseChars) {
            this.inboxTitleVerboseChars = inboxTitleVerboseChars;
        }

        public int getMergedMinChars() {
            return mergedMinChars;
        }

        public void setMergedMinChars(int mergedMinChars) {
            this.mergedMinChars = mergedMinChars;
        }
    }

    public String getPromptVersion() {
        return promptVersion;
    }

    public void setPromptVersion(String promptVersion) {
        this.promptVersion = promptVersion;
    }

    public int getMaxInputChars() {
        return maxInputChars;
    }

    public void setMaxInputChars(int maxInputChars) {
        this.maxInputChars = maxInputChars;
    }

    public int getCorePoolSize() {
        return corePoolSize;
    }

    public void setCorePoolSize(int corePoolSize) {
        this.corePoolSize = corePoolSize;
    }

    public int getMaxPoolSize() {
        return maxPoolSize;
    }

    public void setMaxPoolSize(int maxPoolSize) {
        this.maxPoolSize = maxPoolSize;
    }

    public int getQueueCapacity() {
        return queueCapacity;
    }

    public void setQueueCapacity(int queueCapacity) {
        this.queueCapacity = queueCapacity;
    }

    public int getPerUserMaxConcurrency() {
        return perUserMaxConcurrency;
    }

    public void setPerUserMaxConcurrency(int perUserMaxConcurrency) {
        this.perUserMaxConcurrency = perUserMaxConcurrency;
    }

    public int getBatchMaxItems() {
        return batchMaxItems;
    }

    public void setBatchMaxItems(int batchMaxItems) {
        this.batchMaxItems = batchMaxItems;
    }

    public long getStalePendingSeconds() {
        return stalePendingSeconds;
    }

    public void setStalePendingSeconds(long stalePendingSeconds) {
        this.stalePendingSeconds = stalePendingSeconds;
    }

    public boolean isRecoveryEnabled() {
        return recoveryEnabled;
    }

    public void setRecoveryEnabled(boolean recoveryEnabled) {
        this.recoveryEnabled = recoveryEnabled;
    }

    public Balanced getBalanced() {
        return balanced;
    }

    public void setBalanced(Balanced balanced) {
        this.balanced = balanced == null ? new Balanced() : balanced;
    }
}
