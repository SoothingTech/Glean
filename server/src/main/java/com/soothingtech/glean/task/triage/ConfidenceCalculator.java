package com.soothingtech.glean.task.triage;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 字段级加权置信度（#33，概要设计 5.3.3）。
 *
 * <pre>
 * conf = 0.30*c_time + 0.25*c_place + 0.25*c_type + 0.20*c_title
 * </pre>
 *
 * <p><b>缺失分项的处理</b>：某些分项暂时没有（例如时间/地点解析尚未接入 #31/#32，
 * 或者消息里根本没提地点），此时**按已有分项重新归一化**：
 * `conf = Σ(w_i · c_i) / Σ(w_i | i 有值)`。
 *
 * <p>为什么不把缺失当成 0：那会让「类型与标题都很确定、只是没提地点」的任务永远落在
 * 低置信档，与产品语义相反。归一化后权重含义仍然成立，且等 #31/#32 接入时无需改公式。
 */
public final class ConfidenceCalculator {

    /** 各分项权重，顺序决定展示顺序 */
    public static final Map<String, Double> WEIGHTS;

    static {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("c_time", 0.30);
        weights.put("c_place", 0.25);
        weights.put("c_type", 0.25);
        weights.put("c_title", 0.20);
        WEIGHTS = java.util.Collections.unmodifiableMap(weights);
    }

    private ConfidenceCalculator() {
    }

    /**
     * @param parts 分项置信度（键为 c_time / c_place / c_type / c_title），缺失或非法值会被跳过
     * @return 0..1 的总置信度
     */
    public static double calculate(Map<String, Double> parts) {
        if (parts == null || parts.isEmpty()) {
            return 0.0;
        }
        double weighted = 0.0;
        double weightSum = 0.0;
        for (Map.Entry<String, Double> entry : WEIGHTS.entrySet()) {
            Double value = parts.get(entry.getKey());
            if (value == null || value.isNaN()) {
                continue;
            }
            double clamped = Math.max(0.0, Math.min(1.0, value));
            weighted += clamped * entry.getValue();
            weightSum += entry.getValue();
        }
        if (weightSum == 0.0) {
            return 0.0;
        }
        return Math.max(0.0, Math.min(1.0, weighted / weightSum));
    }

    /** 归一化后，本次实际参与计算的分项（用于证据与解释「为什么是这个分」） */
    public static java.util.Set<String> presentParts(Map<String, Double> parts) {
        if (parts == null) {
            return java.util.Set.of();
        }
        return parts.entrySet().stream()
                .filter(e -> e.getValue() != null && !e.getValue().isNaN())
                .map(Map.Entry::getKey)
                .filter(WEIGHTS::containsKey)
                .collect(java.util.stream.Collectors.toCollection(java.util.LinkedHashSet::new));
    }
}
