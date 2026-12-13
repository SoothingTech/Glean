import { api, apiBlob } from './http'
import type {
  BatchOptimizeResult,
  TaskDetail,
  TaskDetailFull,
  TaskOptimizeActionResult,
  TaskRevisionItem,
} from '../types/api'

/** 任务详情：含来源原文与判读依据（字段区间 + 置信度明细） */
export function getTask(id: string): Promise<TaskDetailFull> {
  return api<TaskDetailFull>({ url: `/tasks/${id}`, method: 'get' })
}
/** 修订历史：最近在前 */
export function getRevisions(id: string, limit = 20): Promise<TaskRevisionItem[]> {
  return api<TaskRevisionItem[]>({
    url: `/tasks/${id}/revisions`,
    method: 'get',
    params: { limit },
  })
}
/** 批量操作单条结果（失败时带错误码，便于逐条提示） */
export interface BatchTaskItemResult {
  taskId: string
  ok: boolean
  code?: string | null
  message?: string | null
}

/** 批量操作响应：逐条结果 + 汇总计数（部分成功语义） */
export interface BatchTaskResult {
  action: string
  successCount: number
  failedCount: number
  results: BatchTaskItemResult[]
}

/**
 * 批量确认 / 忽略（5.7.3.3，≤50 条）。
 * 逐条独立事务：某条失败不影响其他条；带 Idempotency-Key 可安全重试。
 */
export function batchTasks(
  action: 'CONFIRM' | 'CANCEL',
  taskIds: string[],
  idempotencyKey?: string,
): Promise<BatchTaskResult> {
  return api<BatchTaskResult>({
    url: '/tasks/batch',
    method: 'post',
    data: { action, taskIds },
    headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : undefined,
  })
}

/** 撤回自动入程或恢复已忽略事项至收件箱（PENDING_CONFIRM） */
export function reopenTask(taskId: string, version?: number): Promise<TaskDetail> {
  return api<TaskDetail>({
    url: `/tasks/${taskId}/reopen`,
    method: 'post',
    headers: version === undefined ? {} : { 'If-Match': String(version) },
  })
}

/** 导出任务列表（CSV，带 BOM；列顺序由后端冻结） */
export function exportTasksCsv(status?: string): Promise<Blob> {
  const query = status ? `?${new URLSearchParams({ status }).toString()}` : ''
  return apiBlob(`/export/tasks.csv${query}`)
}

/** 单条手动触发 AI 优化（异步派发，立即返回 PENDING 状态） */
export function optimizeTask(
  taskId: string,
  version?: number,
): Promise<TaskOptimizeActionResult> {
  return api<TaskOptimizeActionResult>({
    url: `/tasks/${taskId}/ai-optimize`,
    method: 'post',
    headers: version === undefined ? {} : { 'If-Match': String(version) },
  })
}

/** 批量手动触发 AI 优化（自动跳过已优化/进行中条目，后台按用户并发限流） */
export function batchOptimizeTasks(taskIds: string[]): Promise<BatchOptimizeResult> {
  return api<BatchOptimizeResult>({
    url: '/tasks/batch/ai-optimize',
    method: 'post',
    data: { taskIds },
  })
}

/** 一键还原原文：从 raw_snapshot 恢复规则抽取字段并重置为 NONE */
export function restoreTaskOriginal(taskId: string, version?: number): Promise<TaskDetail> {
  return api<TaskDetail>({
    url: `/tasks/${taskId}/ai-restore`,
    method: 'post',
    headers: version === undefined ? {} : { 'If-Match': String(version) },
  })
}
