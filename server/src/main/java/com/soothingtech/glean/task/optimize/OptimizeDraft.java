package com.soothingtech.glean.task.optimize;

import com.soothingtech.glean.task.domain.TaskType;
import com.soothingtech.glean.task.extract.TimePrecision;

import java.time.OffsetDateTime;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * {@link InboxOptimizeSkill} 解析大模型 JSON 后产出的结构化草案（尚未经后端硬校验护栏清洗）。
 */
public record OptimizeDraft(
        String title,
        TaskForm taskForm,
        TaskType category,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline,
        TimePrecision timePrecision,
        String place,
        String note,
        Double overallConfidence,
        Map<String, Double> confidenceParts,
        Set<String> inferredFromProfile,
        String optimizeReason,
        String model,
        String promptVersion,
        long elapsedMs
) {

    public enum TaskForm {
        SCHEDULE,
        DEADLINE,
        UNSET;

        public static TaskForm parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return null;
            }
            String norm = raw.trim().toUpperCase();
            return switch (norm) {
                case "SCHEDULE", "日程", "EVENT" -> SCHEDULE;
                case "DEADLINE", "截止", "截止任务", "DDL" -> DEADLINE;
                case "UNSET", "NONE", "UNKNOWN", "待补时间" -> UNSET;
                default -> null;
            };
        }
    }

    public OptimizeDraft {
        timePrecision = timePrecision == null ? TimePrecision.UNKNOWN : timePrecision;
        confidenceParts = confidenceParts == null
                ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(confidenceParts));
        inferredFromProfile = inferredFromProfile == null
                ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(inferredFromProfile));
    }

    public boolean hasAnyTime() {
        return windowStart != null || windowEnd != null || deadline != null;
    }

    public boolean hasUsefulField() {
        return (title != null && !title.isBlank())
                || category != null
                || hasAnyTime()
                || (place != null && !place.isBlank())
                || (note != null && !note.isBlank());
    }
}
