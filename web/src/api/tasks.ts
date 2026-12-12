import { api, apiBlob } from './http'
import type { TaskDetail, TaskDetailFull, TaskRevisionItem } from '../types/api'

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
