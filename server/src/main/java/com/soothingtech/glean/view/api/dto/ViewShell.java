package com.soothingtech.glean.view.api.dto;

import java.util.List;

/**
 * 视图统一外壳（5.7.3.1 / 5.7.3.7）：
 * { kind, range, items, nextCursor }。不同 kind 只换 items 内字段子集。
 *
 * <p>kind 取值受 `ViewKind` 约束：calendar / card / gantt / map / table。
 * range 表示服务端实际计算所用的区间与归一后的时区，仅 calendar 等时间型视图填充。
 */
public record ViewShell<T>(
        String kind,
        ViewRange range,
        List<T> items,
        String nextCursor
) {
}
