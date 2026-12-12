package com.soothingtech.glean.task.extract;

import com.soothingtech.glean.task.domain.TaskType;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 规则与模型的字段级合并（#35）：规则优先，模型补位。 */
class ExtractionMergerTest {

    private static Draft ruleDraft() {
        Map<String, EvidenceSpan> evidence = new LinkedHashMap<>();
        evidence.put("type", new EvidenceSpan(0, 2, "快递"));
        Map<String, Double> parts = new LinkedHashMap<>();
        parts.put("c_type", 1.0);
        parts.put("c_title", 0.9);
        return new Draft(TaskType.PICKUP, "取快递", evidence, parts, null, false,
                null, null, null, TimePrecision.UNKNOWN, null, null, null);
    }

    private static Draft modelDraft() {
        Map<String, EvidenceSpan> evidence = new LinkedHashMap<>();
        evidence.put("type", new EvidenceSpan(5, 8, "模型"));
        evidence.put("time", new EvidenceSpan(2, 4, "明天"));
        Map<String, Double> parts = new LinkedHashMap<>();
        parts.put("c_type", 0.6);
        parts.put("c_time", 0.8);
        return new Draft(TaskType.PAYMENT, "模型标题", evidence, parts, null, false,
                null, null, null, TimePrecision.UNKNOWN, null, null, null);
    }

    @Test
    void ruleFieldsWinAndModelFillsTheRest() {
        Draft merged = ExtractionMerger.merge(ruleDraft(), modelDraft());

        assertThat(merged.type()).isEqualTo(TaskType.PICKUP);      // 规则优先
        assertThat(merged.title()).isEqualTo("取快递");
        assertThat(merged.evidence()).containsKeys("type", "time"); // 模型补了 time
        assertThat(merged.evidence().get("type").text()).isEqualTo("快递"); // 同名键保留规则证据
        assertThat(merged.confidenceParts()).containsEntry("c_time", 0.8)
                .containsEntry("c_type", 1.0);
        assertThat(merged.degraded()).isFalse();
    }

    @Test
    void modelFillsMissingTypeWhenRuleMissed() {
        Draft rule = Draft.degraded("LEXICON_MISS", Map.of());
        Draft merged = ExtractionMerger.merge(rule, modelDraft());

        assertThat(merged.type()).isEqualTo(TaskType.PAYMENT);
        assertThat(merged.title()).isEqualTo("模型标题");
        assertThat(merged.degradedReason()).isNull();
        // 规则降级时用 0.0 标记“没产出”，不能覆盖模型补出的字段置信度
        assertThat(merged.confidenceParts()).containsEntry("c_type", 0.6)
                .containsEntry("c_time", 0.8)
                .doesNotContainKey("c_title");
    }

    @Test
    void modelPlaceSurvivesWhenRuleHasNoPlace() {
        Draft rule = Draft.degraded("LEXICON_MISS", Map.of());
        PlaceMatch modelPlace = new PlaceMatch(null, null, java.util.List.of(), 0.7,
                Map.of("text", "学习通"), PlaceMatch.MatchKind.MISS);
        Draft model = new Draft(TaskType.APPOINTMENT, "提交实验报告", Map.of(),
                Map.of("c_type", 0.9, "c_title", 0.9, "c_place", 0.7),
                null, false, null, null, null, TimePrecision.UNKNOWN, null, null, modelPlace);

        Draft merged = ExtractionMerger.merge(rule, model);

        assertThat(merged.placeMatch().rawText()).isEqualTo("学习通");
        assertThat(merged.confidenceParts()).containsEntry("c_place", 0.7);
    }

    @Test
    void emptyModelLeavesRuleUnchanged() {
        Draft rule = ruleDraft();
        assertThat(ExtractionMerger.merge(rule, null)).isSameAs(rule);
    }

    @Test
    void bothMissingKeepsDegradedReason() {
        Draft rule = Draft.degraded("LEXICON_MISS", Map.of());
        Draft model = Draft.degraded("MODEL_UNAVAILABLE", Map.of());
        Draft merged = ExtractionMerger.merge(rule, model);
        assertThat(merged.degraded()).isTrue();
        assertThat(merged.degradedReason()).isEqualTo("LEXICON_MISS");
    }
}