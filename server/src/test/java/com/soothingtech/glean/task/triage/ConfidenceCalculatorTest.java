package com.soothingtech.glean.task.triage;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.within;

/** 加权置信度（#33）：按已有分项归一化，缺失分项不当作 0。 */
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
    void allPartsPresentUsesPlainWeightedSum() {
        double conf = ConfidenceCalculator.calculate(parts(1.0, 1.0, 1.0, 1.0));
        assertThat(conf).isCloseTo(1.0, within(1e-9));
    }

    @Test
    void missingPartsAreRenormalizedNotZeroed() {
        // 只有 type=1.0 与 title=0.9：(0.25*1 + 0.20*0.9) / 0.45
        double conf = ConfidenceCalculator.calculate(parts(null, null, 1.0, 0.9));
        assertThat(conf).isCloseTo((0.25 * 1.0 + 0.20 * 0.9) / 0.45, within(1e-9));
        assertThat(conf).isGreaterThan(0.85);   // 类型+标题都很确定 → 高置信
    }

    @Test
    void looseTypeLandsInMiddleBucket() {
        // type=0.6、title=0.9 → (0.15+0.18)/0.45 = 0.7333
        double conf = ConfidenceCalculator.calculate(parts(null, null, 0.6, 0.9));
        assertThat(conf).isCloseTo(0.7333, within(1e-3));
        assertThat(conf).isBetween(0.60, 0.85);
    }

    @Test
    void emptyOrUnknownPartsGiveZero() {
        assertThat(ConfidenceCalculator.calculate(Map.of())).isZero();
        assertThat(ConfidenceCalculator.calculate(parts(null, null, null, null))).isZero();
        assertThat(ConfidenceCalculator.calculate(Map.of("c_unknown", 1.0))).isZero();
    }

    @Test
    void valuesAreClamped() {
        assertThat(ConfidenceCalculator.calculate(parts(2.0, 2.0, 2.0, 2.0))).isCloseTo(1.0, within(1e-9));
        assertThat(ConfidenceCalculator.calculate(parts(-1.0, -1.0, -1.0, -1.0))).isCloseTo(0.0, within(1e-9));
    }

    @Test
    void presentPartsReportsOnlyKnownWeights() {
        Map<String, Double> map = parts(null, null, 1.0, 0.9);
        map.put("c_unknown", 1.0);
        assertThat(ConfidenceCalculator.presentParts(map)).containsExactly("c_type", "c_title");
    }
}
