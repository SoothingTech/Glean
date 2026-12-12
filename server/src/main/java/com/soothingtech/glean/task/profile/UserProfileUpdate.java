package com.soothingtech.glean.task.profile;

import java.util.List;

/**
 * PUT /api/v1/profile 请求。
 *
 * <p>{@code enabled} 为 null 表示沿用当前值；{@code entries} 为 null 表示沿用当前条目
 * （只切换开关时不用重传整个列表）。
 */
public record UserProfileUpdate(
        Boolean enabled,
        List<Entry> entries
) {

    public record Entry(
            String id,
            String category,
            String content
    ) {
    }
}
