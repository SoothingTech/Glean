package com.soothingtech.glean.task.triage;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * 字段级加权置信度（#33，概要设计 5.3.3）。
 *
 * <pre>
 * conf = Σ(w_i · c_i) / Σ(w_i | i 有值)
 * </pre>
 *
 * <p><b>为什么是归一化而不是纯加权和</b>：时间/地点解析（#31/#32）尚未接入时，
 * 若把缺失分项当 0，"类型与标题都确定、只是没提地点"的任务永远进不了高置信档。
 * 归一化让权重在「本次可用的分项」上重新分配，等 #31/#32 接入后自动纳入。
 *
 * <p><b>但高置信 ≠ 可自动入库</b>：是否自动确认由 {@link TriagePolicy} 结合
 * {@code requireTimeForAutoConfirm} 判定——没有时间的任务排不进日程。
 *
 * <p>返回值统一保留 <b>两位小数</b>：数据库列是 {@code numeric(3,2)}，判定、落库、
 * 证据必须是同一个值，否则会出现「展示 0.85 / 状态待确认」这类不一致。
 */
public final class ConfidenceCalculator {

    /** 默认权重（概要设计 5.3.3） */
    public static final Map<String, Double> DEFAULT_WEIGHTS;

    static {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("c_time", 0.30);
        weights.put("c_place", 0.25);
        weights.put("c_type", 0.25);
        weights.put("c_title", 0.20);
        DEFAULT_WEIGHTS = Collections.unmodifiableMap(weights);
    }

    private ConfidenceCalculator() {
    }

    public static double calculate(Map<String, Double> parts) {
        return calculate(parts, DEFAULT_WEIGHTS);
    }

    /**
     * @param parts   分项置信度（c_time / c_place / c_type / c_title），缺失或 NaN 会被跳过
     * @param weights 权重表；只统计权重表里出现的键
     * @return 0..1 的置信度，保留两位小数
     */
    public static double calculate(Map<String, Double> parts, Map<String, Double> weights) {
        if (parts == null || parts.isEmpty() || weights == null || weights.isEmpty()) {
            return 0.0;
        }
        double weighted = 0.0;
        double weightSum = 0.0;
        for (Map.Entry<String, Double> entry : weights.entrySet()) {
            Double value = parts.get(entry.getKey());
            if (value == null || value.isNaN() || value.isInfinite()) {
                continue;
            }
            double clamped = Math.max(0.0, Math.min(1.0, value));
            double weight = entry.getValue() == null ? 0.0 : entry.getValue();
            weighted += clamped * weight;
            weightSum += weight;
        }
        if (weightSum <= 0.0) {
            return 0.0;
        }
        return round2(weighted / weightSum);
    }

    /** 两位小数（HALF_UP），与数据库 numeric(3,2) 对齐 */
    public static double round2(double value) {
        return BigDecimal.valueOf(value).setScale(2, RoundingMode.HALF_UP).doubleValue();
    }

    /** 本次实际参与计算的分项，按权重表的顺序返回 */
    public static Set<String> presentParts(Map<String, Double> parts, Map<String, Double> weights) {
        if (parts == null || weights == null) {
            return Set.of();
        }
        Set<String> present = new LinkedHashSet<>();
        for (String key : weights.keySet()) {
            Double value = parts.get(key);
            if (value != null && !value.isNaN() && !value.isInfinite()) {
                present.add(key);
            }
        }
        return present;
    }

    /** 各分项对总分的贡献（value × weight / 权重和），便于解释「为什么是这个分」 */
    public static Map<String, Object> explain(Map<String, Double> parts, Map<String, Double> weights) {
        Map<String, Object> detail = new LinkedHashMap<>();
        if (parts == null || weights == null) {
            return detail;
        }
        double weightSum = 0.0;
        for (Map.Entry<String, Double> entry : weights.entrySet()) {
            Double value = parts.get(entry.getKey());
            if (value != null && !value.isNaN() && !value.isInfinite()) {
                weightSum += entry.getValue() == null ? 0.0 : entry.getValue();
            }
        }
        if (weightSum <= 0.0) {
            return detail;
        }
        for (Map.Entry<String, Double> entry : weights.entrySet()) {
            Double value = parts.get(entry.getKey());
            if (value == null || value.isNaN() || value.isInfinite()) {
                continue;
            }
            double weight = entry.getValue() == null ? 0.0 : entry.getValue();
            Map<String, Object> node = new LinkedHashMap<>();
            node.put("value", round2(Math.max(0.0, Math.min(1.0, value))));
            node.put("weight", weight);
            node.put("contribution", round2(weight / weightSum * Math.max(0.0, Math.min(1.0, value))));
            detail.put(entry.getKey(), node);
        }
        return detail;
    }
}
