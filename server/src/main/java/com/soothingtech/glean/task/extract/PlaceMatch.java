package com.soothingtech.glean.task.extract;

import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 一条地点原文对齐到本地 POI 词典的结果（#32）。
 *
 * <p>三档语义：
 * <ul>
 *   <li>{@link MatchKind#UNIQUE}：唯一命中，{@code placeId} 非空，{@code confidence >= 0.85}</li>
 *   <li>{@link MatchKind#AMBIGUOUS}：多个候选，{@code placeId == null}，{@code confidence <= 0.5}，绝不硬选</li>
 *   <li>{@link MatchKind#MISS}：未命中，{@code placeId == null}，{@code confidence <= 0.4}，原文保留在 evidence</li>
 * </ul>
 *
 * @param placeId    命中唯一 POI 时的 id；其余档为 {@code null}
 * @param name       命中唯一 POI 时的正式名；其余档为 {@code null}
 * @param candidates 候选清单（唯一命中时为单元素，未命中时为空）
 * @param confidence {@code c_place}
 * @param evidence   已组装好的 evidence 节点，直接并入 {@code task.evidence}
 * @param kind       三档判定
 */
public record PlaceMatch(
        UUID placeId,
        String name,
        List<String> candidates,
        double confidence,
        Map<String, Object> evidence,
        MatchKind kind
) {

    public enum MatchKind {
        /** 唯一命中 */
        UNIQUE,
        /** 多候选 */
        AMBIGUOUS,
        /** 未命中 */
        MISS
    }

    public PlaceMatch {
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        evidence = evidence == null ? Map.of() : Map.copyOf(evidence);
    }

    /** 没有任何地点信息时使用 */
    public static PlaceMatch none() {
        return new PlaceMatch(null, null, List.of(), 0.0, Map.of(), MatchKind.MISS);
    }

    public boolean aligned() {
        return kind == MatchKind.UNIQUE && placeId != null;
    }

    /** 提取到的原始地点短语（词典未命中但正则识别出实体地点或线上平台时非空） */
    public String rawText() {
        Object raw = evidence.get("text");
        if (raw == null) {
            return null;
        }
        String text = String.valueOf(raw).trim();
        return text.isEmpty() ? null : text;
    }
}
