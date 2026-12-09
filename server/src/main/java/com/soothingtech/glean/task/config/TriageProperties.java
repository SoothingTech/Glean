package com.soothingtech.glean.task.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 置信度分流阈值（#33）。与需求说明书表 5、概要设计 5.3.3 的 0.85 / 0.60 一致，
 * 放在配置里便于「动态配置热更新」后续接入。
 */
@ConfigurationProperties(prefix = "glean.task.triage")
public class TriageProperties {

    /** ≥ 该值直接入库（CONFIRMED） */
    private double high = 0.85;

    /** < 该值静默进收件箱（CANDIDATE）；介于两者之间进待确认 */
    private double low = 0.60;

    public double getHigh() {
        return high;
    }

    public void setHigh(double high) {
        this.high = high;
    }

    public double getLow() {
        return low;
    }

    public void setLow(double low) {
        this.low = low;
    }
}
