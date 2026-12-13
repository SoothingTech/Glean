package com.soothingtech.glean.task.ai;

import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.Draft;
import com.soothingtech.glean.task.extract.EvidenceSpan;
import com.soothingtech.glean.task.extract.PlaceMatch;
import com.soothingtech.glean.task.extract.TimePrecision;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 预览缓存：token、文本哈希校验与 Draft 还原。 */
class AiPreviewStoreTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void savesAndRestoresDraftOnlyForSameText() {
        AtomicReference<String> stored = new AtomicReference<>();
        StringRedisTemplate redis = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> ops = mock(ValueOperations.class);
        when(redis.opsForValue()).thenReturn(ops);
        doAnswer(invocation -> {
            stored.set(invocation.getArgument(1));
            return null;
        }).when(ops).set(anyString(), anyString(), any(Duration.class));
        when(ops.get(anyString())).thenAnswer(invocation -> stored.get());

        AiPreviewStore store = new AiPreviewStore(redis, objectMapper);
        UUID userId = UUID.randomUUID();
        String text = "交实验报告";
        String previewId = store.save(userId, text, draft(), true, "extract/v1@test");
        assertThat(previewId).isNotBlank();

        Optional<AiPreviewStore.PreviewResult> restored = store.get(userId, previewId, text);
        assertThat(restored).isPresent();
        assertThat(restored.get().modelUsed()).isTrue();
        Draft draft = restored.get().draft();
        assertThat(draft.type()).isEqualTo(TaskType.APPOINTMENT);
        assertThat(draft.title()).isEqualTo("提交实验报告");
        assertThat(draft.deadline()).isEqualTo(OffsetDateTime.parse("2026-12-13T15:00:00+08:00"));
        assertThat(draft.evidence().get("title").text()).isEqualTo("交实验报告");
        assertThat(draft.placeMatch().rawText()).isEqualTo("学习通");

        assertThat(store.get(userId, previewId, "另一段文本")).isEmpty();
    }

    private static Draft draft() {
        PlaceMatch place = new PlaceMatch(null, null, List.of(), 0.7,
                Map.of("text", "学习通"), PlaceMatch.MatchKind.MISS);
        return new Draft(
                TaskType.APPOINTMENT,
                "提交实验报告",
                Map.of("title", new EvidenceSpan(0, 5, "交实验报告")),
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
