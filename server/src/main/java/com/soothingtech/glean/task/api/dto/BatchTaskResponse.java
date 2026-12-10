package com.soothingtech.glean.task.api.dto;

import java.util.List;

/**
 * 批量操作响应：逐条结果 + 汇总计数。
 *
 * @param action      实际执行的动作
 * @param successCount 成功条数
 * @param failedCount  失败条数
 * @param results     逐条结果（顺序与请求一致）
 */
public record BatchTaskResponse(
        String action,
        int successCount,
        int failedCount,
        List<BatchTaskResultView> results) {
}
