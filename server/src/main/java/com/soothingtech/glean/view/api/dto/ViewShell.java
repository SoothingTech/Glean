package com.soothingtech.glean.view.api.dto;

import java.util.List;

/**
 * 视图统一外壳（5.7.3.5）：不同 kind 只换 items 内的字段子集，前端复用渲染管线。
 */
public record ViewShell<T>(
        String kind,
        List<T> items,
        String nextCursor
) {
}
