package com.soothingtech.glean.task.profile;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * GET /api/v1/profile：用户信息库。
 *
 * @param available   当前用户的大模型是否已启用；未启用时前端禁用“启用信息库”
 * @param storagePath 本机文件相对路径，用于向用户说明数据存在哪里
 */
public record UserProfileView(
        boolean enabled,
        boolean available,
        List<UserProfileEntry> entries,
        String storagePath,
        OffsetDateTime updatedAt
) {
}
