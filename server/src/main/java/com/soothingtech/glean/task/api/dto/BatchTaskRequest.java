package com.soothingtech.glean.task.api.dto;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 批量操作请求（5.7.3.3）：<b>确认 / 忽略 / 改期</b>，上限 50 条。
 *
 * @param action      CONFIRM / CANCEL / RESCHEDULE
 * @param taskIds     任务 id 列表
 * @param windowStart 改期用：新时段开始
 * @param windowEnd   改期用：新时段结束
 * @param deadline    改期用：新截止时间
 */
public record BatchTaskRequest(
        String action,
        List<java.util.UUID> taskIds,
        OffsetDateTime windowStart,
        OffsetDateTime windowEnd,
        OffsetDateTime deadline) {
}
