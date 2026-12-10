package com.soothingtech.glean.plan.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/** TaskClosed 订阅配置（5.4.2）。 */
@ConfigurationProperties(prefix = "glean.plan.task-closed")
public class TaskClosedProperties {

    /** 是否订阅读事件；默认开启 */
    private boolean enabled = true;

    /** 消费组后缀（测试用，避免与其它实例抢消息） */
    private String groupSuffix = "";

    /** pending 空闲多久允许 reclaim（毫秒） */
    private long claimIdleMillis = 60000;

    /** 最多处理几次，超过进死信（毒消息兜底） */
    private int maxDeliveryAttempts = 3;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getGroupSuffix() {
        return groupSuffix;
    }

    public void setGroupSuffix(String groupSuffix) {
        this.groupSuffix = groupSuffix;
    }

    public long getClaimIdleMillis() {
        return claimIdleMillis;
    }

    public void setClaimIdleMillis(long claimIdleMillis) {
        this.claimIdleMillis = claimIdleMillis;
    }

    public int getMaxDeliveryAttempts() {
        return maxDeliveryAttempts;
    }

    public void setMaxDeliveryAttempts(int maxDeliveryAttempts) {
        this.maxDeliveryAttempts = maxDeliveryAttempts;
    }
}
