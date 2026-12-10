package com.soothingtech.glean.task.api.dto;

import java.util.UUID;

/**
 * 批量操作单条结果：部分失败时前端可以逐条提示，而不是整体回滚。
 *
 * @param taskId  任务 id
 * @param ok      是否成功
 * @param code    失败时的错误码（成功为 null）
 * @param message 失败原因（成功为 null）
 */
public record BatchTaskResultView(UUID taskId, boolean ok, String code, String message) {
}
