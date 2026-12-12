package com.soothingtech.glean.task.profile;

import java.time.OffsetDateTime;

/**
 * 用户信息库中的一条事实/偏好。
 *
 * @param id        稳定 id，前端用于增删改
 * @param category  IDENTITY / PLACE / SCHEDULE / PREFERENCE / OTHER
 * @param content   自然语言描述，例如“常用取件点：南门菜鸟驿站”
 * @param updatedAt 最后更新时间
 */
public record UserProfileEntry(
        String id,
        String category,
        String content,
        OffsetDateTime updatedAt
) {

    public static final String CATEGORY_IDENTITY = "IDENTITY";
    public static final String CATEGORY_PLACE = "PLACE";
    public static final String CATEGORY_SCHEDULE = "SCHEDULE";
    public static final String CATEGORY_PREFERENCE = "PREFERENCE";
    public static final String CATEGORY_OTHER = "OTHER";

    public static String normalizeCategory(String raw) {
        if (raw == null) {
            return CATEGORY_OTHER;
        }
        return switch (raw.trim().toUpperCase()) {
            case CATEGORY_IDENTITY -> CATEGORY_IDENTITY;
            case CATEGORY_PLACE -> CATEGORY_PLACE;
            case CATEGORY_SCHEDULE -> CATEGORY_SCHEDULE;
            case CATEGORY_PREFERENCE -> CATEGORY_PREFERENCE;
            default -> CATEGORY_OTHER;
        };
    }

    public static String categoryLabel(String category) {
        return switch (normalizeCategory(category)) {
            case CATEGORY_IDENTITY -> "身份";
            case CATEGORY_PLACE -> "地点";
            case CATEGORY_SCHEDULE -> "日程";
            case CATEGORY_PREFERENCE -> "偏好";
            default -> "其他";
        };
    }
}
