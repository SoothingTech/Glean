package com.soothingtech.glean.task.config;

import com.soothingtech.glean.task.triage.ConfidenceCalculator;
import jakarta.annotation.PostConstruct;
import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 置信度与三档分流配置（#33）。
 *
 * <p>权重与阈值都放在配置里：issue #33 的验收要求「调整权重或阈值只需改配置，不改代码」。
 * 键名沿用概要设计 5.3.3 的分项命名（c_time / c_place / c_type / c_title）。
 */
@ConfigurationProperties(prefix = "glean.task.triage")
public class TriageProperties {

    /** ≥ 该值可自动入库（还需满足 requireTimeForAutoConfirm） */
    private double high = 0.85;

    /** < 该值静默进候选；介于两者之间进待确认 */
    private double low = 0.60;

    /**
     * 自动入库是否要求时间分项存在。
     *
     * <p>默认 true：没有时间的任务排不进日程，自动确认只会制造无法排程的条目。
     * 等 #31 时间归一化接入后，带时间的任务才会真正进入 CONFIRMED。
     */
    private boolean requireTimeForAutoConfirm = true;

    /** 分项权重；缺省即概要设计 5.3.3 的 0.30 / 0.25 / 0.25 / 0.20 */
    private Map<String, Double> weights = new LinkedHashMap<>(ConfidenceCalculator.DEFAULT_WEIGHTS);

    @PostConstruct
    void validate() {
        if (!(low >= 0.0 && high <= 1.0 && high > low)) {
            throw new IllegalStateException(
                    "glean.task.triage 配置非法：需满足 0 <= low < high <= 1，当前 low=" + low + " high=" + high);
        }
        if (weights == null || weights.isEmpty()) {
            throw new IllegalStateException("glean.task.triage.weights 不能为空");
        }
        for (Map.Entry<String, Double> entry : weights.entrySet()) {
            if (entry.getValue() == null || entry.getValue() <= 0.0) {
                throw new IllegalStateException(
                        "glean.task.triage.weights 权重必须为正：key=" + entry.getKey() + " value=" + entry.getValue());
            }
        }
    }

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

    public boolean isRequireTimeForAutoConfirm() {
        return requireTimeForAutoConfirm;
    }

    public void setRequireTimeForAutoConfirm(boolean requireTimeForAutoConfirm) {
        this.requireTimeForAutoConfirm = requireTimeForAutoConfirm;
    }

    public Map<String, Double> getWeights() {
        return weights;
    }

    public void setWeights(Map<String, Double> weights) {
        this.weights = weights;
    }
}
