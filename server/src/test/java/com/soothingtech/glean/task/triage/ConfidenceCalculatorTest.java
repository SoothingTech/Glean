package com.soothingtech.glean.task.triage;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 加权置信度（#33）：归一化、两位小数、权重可配。 */
class ConfidenceCalculatorTest {

    private static Map<String, Double> parts(Double time, Double place, Double type, Double title) {
        Map<String, Double> map = new LinkedHashMap<>();
        if (time != null) map.put("c_time", time);
        if (place != null) map.put("c_place", place);
        if (type != null) map.put("c_type", type);
        if (title != null) map.put("c_title", title);
        return map;
    }

    @Test
    void allPartsPresentGivesWeightedAverage() {
        assertThat(ConfidenceCalculator.calculate(parts(1.0, 1.0, 1.0, 1.0))).isEqualTo(1.00);
    }

    @Test
    void missingPartsAreRenormalized() {
        // 只有 type=1.0 与 title=1.0：(0.25+0.20)/0.45 = 1.0
        assertThat(ConfidenceCalculator.calculate(parts(null, null, 1.0, 1.0))).isEqualTo(1.00);
    }

    @Test
    void suggestedTypeLandsInMiddleRange() {
        // RuleExtractor 的 C_TYPE_SUGGESTED=0.6，标题完整=1.0 → (0.15+0.20)/0.45 = 0.7778 → 0.78
        double conf = ConfidenceCalculator.calculate(parts(null, null, 0.6, 1.0));
        assertThat(conf).isCloseTo(0.78, within(1e-9));
        assertThat(conf).isBetween(0.60, 0.85);
    }

    @Test
    void evidenceMissingTypeStaysBelowMiddle() {
        // C_TYPE_EVIDENCE_MISSING=0.3：(0.075+0.20)/0.45 = 0.6111 → 0.61
        assertThat(ConfidenceCalculator.calculate(parts(null, null, 0.3, 1.0))).isCloseTo(0.61, within(1e-9));
    }

    @Test
    void customWeightsAreHonoured() {
        Map<String, Double> weights = new LinkedHashMap<>();
        weights.put("c_type", 1.0);
        weights.put("c_title", 3.0);
        // (0.6*1 + 1.0*3)/4 = 0.9
        assertThat(ConfidenceCalculator.calculate(parts(null, null, 0.6, 1.0), weights))
                .isCloseTo(0.90, within(1e-9));
    }

    @Test
    void emptyOrUnknownPartsGiveZero() {
        assertThat(ConfidenceCalculator.calculate(Map.of())).isZero();
        assertThat(ConfidenceCalculator.calculate(Map.of("c_unknown", 1.0))).isZero();
    }

    @Test
    void valuesAreClampedAndRounded() {
        assertThat(ConfidenceCalculator.calculate(parts(2.0, 2.0, 2.0, 2.0))).isEqualTo(1.00);
        assertThat(ConfidenceCalculator.calculate(parts(-1.0, -1.0, -1.0, -1.0))).isZero();
        assertThat(ConfidenceCalculator.round2(0.7778)).isEqualTo(0.78);
        assertThat(ConfidenceCalculator.round2(0.6149)).isEqualTo(0.61);
    }

    @Test
    void presentPartsFollowsWeightOrder() {
        Map<String, Double> map = parts(null, null, 1.0, 1.0);
        map.put("c_unknown", 1.0);
        assertThat(ConfidenceCalculator.presentParts(map, ConfidenceCalculator.DEFAULT_WEIGHTS))
                .containsExactly("c_type", "c_title");
    }

    @Test
    void explainListsContributionPerPart() {
        Map<String, Object> explain = ConfidenceCalculator.explain(
                parts(null, null, 0.6, 1.0), ConfidenceCalculator.DEFAULT_WEIGHTS);
        assertThat(explain).containsKeys("c_type", "c_title");
        @SuppressWarnings("unchecked")
        Map<String, Object> typeNode = (Map<String, Object>) explain.get("c_type");
        assertThat(typeNode.get("weight")).isEqualTo(0.25);
        assertThat((Double) typeNode.get("contribution")).isEqualTo(0.33);   // 贡献也保留两位
    }
}
