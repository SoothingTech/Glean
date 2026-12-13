package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.common.Times;
import com.soothingtech.glean.task.domain.AiOptimizeStatus;
import com.soothingtech.glean.task.domain.Task;
import com.soothingtech.glean.task.domain.TaskType;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.UUID;

/**
 * 首次 AI 优化前的规则抽取字段快照捕获与一键还原工具。
 *
 * <p>严格只覆盖可被 AI 优化的字段，绝不触碰原始消息、来源渠道与发件人身份（{@code senderLabel}）。
 */
public final class TaskRawSnapshot {

    private TaskRawSnapshot() {
    }

    /** 捕获当前规则抽取状态快照（仅在首次 AI 优化落库前调用） */
    public static Map<String, Object> capture(Task task) {
        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("capturedAt", OffsetDateTime.now(Times.ZONE).toString());
        snap.put("title", task.getTitle());
        snap.put("type", task.getType() == null ? TaskType.APPOINTMENT.code() : task.getType().code());
        snap.put("windowStart", task.getWindowStart() == null ? null : Times.of(task.getWindowStart()).toString());
        snap.put("windowEnd", task.getWindowEnd() == null ? null : Times.of(task.getWindowEnd()).toString());
        snap.put("deadline", task.getDeadline() == null ? null : Times.of(task.getDeadline()).toString());
        snap.put("timePrecision", task.getTimePrecision());
        snap.put("placeId", task.getPlaceId() == null ? null : task.getPlaceId().toString());
        snap.put("placeText", task.getPlaceText());
        snap.put("note", task.getNote());
        snap.put("confidence", task.getConfidence() == null ? 0.0 : task.getConfidence().doubleValue());
        snap.put("degradedReason", task.getDegradedReason());

        Map<String, Object> evidence = task.getEvidence();
        if (evidence != null) {
            copyIfPresent(evidence, snap, "confidenceTotal", "evidenceConfidenceTotal");
            copyIfPresent(evidence, snap, "confidenceParts", "evidenceConfidenceParts");
            copyIfPresent(evidence, snap, "confidencePartsUsed", "evidenceConfidencePartsUsed");
            copyIfPresent(evidence, snap, "confidenceExplain", "evidenceConfidenceExplain");
            copyIfPresent(evidence, snap, "triageReasons", "evidenceTriageReasons");
            copyIfPresent(evidence, snap, "place", "evidencePlace");
            copyIfPresent(evidence, snap, "timePrecision", "evidenceTimePrecision");
        }
        return snap;
    }

    /** 将任务从 {@code rawSnapshot} 精确还原至规则抽取状态并重置 AI 优化状态为 NONE */
    public static void restore(Task task) {
        Map<String, Object> snap = task.getRawSnapshot();
        if (snap == null || snap.isEmpty()) {
            return;
        }
        String title = asString(snap.get("title"));
        if (title != null && !title.isBlank()) {
            task.setTitle(title);
        }
        TaskType type = TaskType.fromCode(asString(snap.get("type")));
        if (type != null) {
            task.setType(type);
        }
        task.setWindowStart(parseTime(snap.get("windowStart")));
        task.setWindowEnd(parseTime(snap.get("windowEnd")));
        task.setDeadline(parseTime(snap.get("deadline")));
        task.setTimePrecision(asString(snap.get("timePrecision")));
        task.setPlaceId(parseUuid(snap.get("placeId")));
        task.setPlaceText(asString(snap.get("placeText")));
        task.setNote(asString(snap.get("note")));
        task.setDegradedReason(asString(snap.get("degradedReason")));

        Double conf = asDouble(snap.get("confidence"));
        if (conf != null) {
            task.setConfidence(BigDecimal.valueOf(Math.max(0.0, Math.min(1.0, conf)))
                    .setScale(2, RoundingMode.HALF_UP));
        }

        Map<String, Object> evidence = task.getEvidence() == null
                ? new LinkedHashMap<>()
                : new LinkedHashMap<>(task.getEvidence());
        evidence.remove("aiOptimizeTrace");
        restoreEvidenceKey(snap, evidence, "evidenceConfidenceTotal", "confidenceTotal");
        restoreEvidenceKey(snap, evidence, "evidenceConfidenceParts", "confidenceParts");
        restoreEvidenceKey(snap, evidence, "evidenceConfidencePartsUsed", "confidencePartsUsed");
        restoreEvidenceKey(snap, evidence, "evidenceConfidenceExplain", "confidenceExplain");
        restoreEvidenceKey(snap, evidence, "evidenceTriageReasons", "triageReasons");
        restoreEvidenceKey(snap, evidence, "evidencePlace", "place");
        restoreEvidenceKey(snap, evidence, "evidenceTimePrecision", "timePrecision");
        task.setEvidence(evidence);

        task.setAiOptimizeStatus(AiOptimizeStatus.NONE);
        task.setAiOptimizeReason(null);
        task.setRawSnapshot(null);
    }

    private static void copyIfPresent(Map<String, Object> src, Map<String, Object> dst,
                                      String srcKey, String dstKey) {
        if (src.containsKey(srcKey)) {
            dst.put(dstKey, src.get(srcKey));
        }
    }

    private static void restoreEvidenceKey(Map<String, Object> snap, Map<String, Object> evidence,
                                           String snapKey, String evidenceKey) {
        if (snap.containsKey(snapKey)) {
            Object val = snap.get(snapKey);
            if (val == null) {
                evidence.remove(evidenceKey);
            } else {
                evidence.put(evidenceKey, val);
            }
        } else {
            evidence.remove(evidenceKey);
        }
    }

    private static String asString(Object val) {
        if (val == null) {
            return null;
        }
        String s = String.valueOf(val).trim();
        return s.isEmpty() ? null : s;
    }

    private static Double asDouble(Object val) {
        if (val instanceof Number n) {
            return n.doubleValue();
        }
        if (val instanceof String s && !s.isBlank()) {
            try {
                return Double.parseDouble(s.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static OffsetDateTime parseTime(Object val) {
        String s = asString(val);
        if (s == null) {
            return null;
        }
        try {
            return Times.of(OffsetDateTime.parse(s));
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static UUID parseUuid(Object val) {
        String s = asString(val);
        if (s == null) {
            return null;
        }
        try {
            return UUID.fromString(s);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
