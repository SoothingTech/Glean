package com.soothingtech.glean.task.profile;

import java.time.OffsetDateTime;

/**
 * 用户信息库中的一条事实/偏好/排程习惯。
 *
 * @param id        稳定 id，前端用于增删改
 * @param category  IDENTITY / PLACE / SCHEDULE / PREFERENCE / SCHEDULE_HABIT / OTHER
 * @param content   自然语言描述，例如“常用取件点：南门菜鸟驿站”或“17:30–19:00 晚饭时段不排任务”
 * @param updatedAt 最后更新时间
 * @param source    来源：MANUAL（人工维护）/ AI_LEARNED（AI 自动学习）
 * @param locked    是否锁定：锁定后 AI 自动提炼绝不覆盖或删除
 */
public record UserProfileEntry(
        String id,
        String category,
        String content,
        OffsetDateTime updatedAt,
        String source,
        boolean locked
) {

    public static final String CATEGORY_IDENTITY = "IDENTITY";
    public static final String CATEGORY_PLACE = "PLACE";
    public static final String CATEGORY_SCHEDULE = "SCHEDULE";
    public static final String CATEGORY_PREFERENCE = "PREFERENCE";
    public static final String CATEGORY_SCHEDULE_HABIT = "SCHEDULE_HABIT";
    public static final String CATEGORY_OTHER = "OTHER";

    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_AI_LEARNED = "AI_LEARNED";

    public UserProfileEntry {
        category = normalizeCategory(category);
        source = normalizeSource(source);
    }

    /** 向后兼容旧 4 参构造（默认人工创建、未锁定） */
    public UserProfileEntry(String id, String category, String content, OffsetDateTime updatedAt) {
        this(id, category, content, updatedAt, SOURCE_MANUAL, false);
    }

    public boolean isAiLearned() {
        return SOURCE_AI_LEARNED.equals(source);
    }

    public boolean isScheduleHabit() {
        return CATEGORY_SCHEDULE_HABIT.equals(category);
    }

    public static String normalizeCategory(String raw) {
        if (raw == null) {
            return CATEGORY_OTHER;
        }
        return switch (raw.trim().toUpperCase()) {
            case CATEGORY_IDENTITY -> CATEGORY_IDENTITY;
            case CATEGORY_PLACE -> CATEGORY_PLACE;
            case CATEGORY_SCHEDULE -> CATEGORY_SCHEDULE;
            case CATEGORY_PREFERENCE -> CATEGORY_PREFERENCE;
            case CATEGORY_SCHEDULE_HABIT, "HABIT" -> CATEGORY_SCHEDULE_HABIT;
            default -> CATEGORY_OTHER;
        };
    }

    public static String normalizeSource(String raw) {
        if (raw == null || raw.isBlank()) {
            return SOURCE_MANUAL;
        }
        return SOURCE_AI_LEARNED.equalsIgnoreCase(raw.trim()) ? SOURCE_AI_LEARNED : SOURCE_MANUAL;
    }

    public static String categoryLabel(String category) {
        return switch (normalizeCategory(category)) {
            case CATEGORY_IDENTITY -> "身份";
            case CATEGORY_PLACE -> "地点";
            case CATEGORY_SCHEDULE -> "日程";
            case CATEGORY_PREFERENCE -> "偏好";
            case CATEGORY_SCHEDULE_HABIT -> "排程习惯";
            default -> "其他";
        };
    }
}
