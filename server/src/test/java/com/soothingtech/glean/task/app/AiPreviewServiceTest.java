package com.soothingtech.glean.task.app;

import com.soothingtech.glean.ingest.pipeline.RulePrefilter;
import com.soothingtech.glean.task.ai.AiPreviewStore;
import com.soothingtech.glean.task.api.dto.AiPreviewRequest;
import com.soothingtech.glean.task.api.dto.AiPreviewView;
import com.soothingtech.glean.task.config.ExtractionProperties;
import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.ExtractionGateway;
import com.soothingtech.glean.task.extract.ExtractionRequest;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.RuleExtractor;
import com.soothingtech.glean.task.extract.TimePrecision;
import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** AI 处理预览：规则 + 模型合并、模型失败退回规则。 */
class AiPreviewServiceTest {

    @Test
    void returnsMergedPreviewFromModel() {
        RuleExtractor ruleExtractor = ruleExtractor();
        ExtractionGateway gateway = new ExtractionGateway() {
            @Override
            public Optional<Draft> extract(ExtractionRequest request) {
                return Optional.of(modelDraft());
            }

            @Override
            public String promptVersion() {
                return "test/v1";
            }
        };
        AiPreviewService service = new AiPreviewService(
                ruleExtractor, gateway, properties(), mock(AiPreviewStore.class));

        AiPreviewView view = service.preview(UUID.randomUUID(), new AiPreviewRequest(
                "明天下午三点前把实验报告交到学习通",
                OffsetDateTime.parse("2026-12-12T10:00:00+08:00")));

        assertThat(view.title()).isEqualTo("提交实验报告");
        assertThat(view.type()).isEqualTo("APPOINTMENT");
        assertThat(view.typeLabel()).isEqualTo("约定");
        assertThat(view.place()).isEqualTo("学习通");
        assertThat(view.deadline()).isEqualTo(OffsetDateTime.parse("2026-12-13T15:00:00+08:00"));
        assertThat(view.confidence()).isGreaterThan(0.0);
        assertThat(view.modelUsed()).isTrue();
        assertThat(view.promptVersion()).isEqualTo("test/v1");
    }

    @Test
    void fallsBackToRuleWhenModelFails() {
        ExtractionGateway gateway = new ExtractionGateway() {
            @Override
            public Optional<Draft> extract(ExtractionRequest request) {
                throw new IllegalStateException("model down");
            }

            @Override
            public String promptVersion() {
                return "test/v1";
            }
        };
        AiPreviewService service = new AiPreviewService(
                ruleExtractor(), gateway, properties(), mock(AiPreviewStore.class));

        AiPreviewView view = service.preview(UUID.randomUUID(), new AiPreviewRequest(
                "随便聊聊", OffsetDateTime.now()));

        assertThat(view.modelUsed()).isFalse();
        assertThat(view.degradedReason()).isEqualTo("LEXICON_MISS");
        assertThat(view.title()).isNull();
    }

    @Test
    void reportsEmptyResultWhenModelFindsNoTask() {
        ExtractionGateway gateway = new ExtractionGateway() {
            @Override
            public Optional<Draft> extract(ExtractionRequest request) {
                return Optional.empty();
            }

            @Override
            public String lastFailure() {
                return "EMPTY_RESULT";
            }

            @Override
            public String promptVersion() {
                return "test/v1";
            }
        };
        AiPreviewService service = new AiPreviewService(
                ruleExtractor(), gateway, properties(), mock(AiPreviewStore.class));

        AiPreviewView view = service.preview(UUID.randomUUID(), new AiPreviewRequest(
                "你在信息楼吗\n在啊", OffsetDateTime.now()));

        // 模型被调用但判断没有待办：前端据此显示“模型已分析”，而不是“AI 未生效”
        assertThat(view.modelUsed()).isFalse();
        assertThat(view.modelError()).isEqualTo("EMPTY_RESULT");
    }

    private static RuleExtractor ruleExtractor() {
        RulePrefilter prefilter = mock(RulePrefilter.class);
        when(prefilter.evaluate(anyString()))
                .thenReturn(new RulePrefilter.PrefilterResult(false, List.of(), null, 0.0));
        return new RuleExtractor(prefilter);
    }

    private static ExtractionProperties properties() {
        ExtractionProperties properties = new ExtractionProperties();
        properties.setMaxInputChars(500);
        return properties;
    }

    private static Draft modelDraft() {
        PlaceMatch place = new PlaceMatch(null, null, List.of(), 0.7,
                Map.of("text", "学习通"), PlaceMatch.MatchKind.MISS);
        return new Draft(
                TaskType.APPOINTMENT,
                "提交实验报告",
                Map.of(),
                Map.of("c_type", 0.9, "c_title", 0.9, "c_time", 0.9, "c_place", 0.7),
                null,
                false,
                null,
                null,
                OffsetDateTime.parse("2026-12-13T15:00:00+08:00"),
                TimePrecision.MINUTE,
                null,
                null,
                place);
    }
}
