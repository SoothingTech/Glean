import { api, apiBlob } from './http'
import type { TaskDetailFull } from '../types/api'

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
/** 导出任务列表（CSV，带 BOM；列顺序由后端冻结） */
export function exportTasksCsv(status?: string): Promise<Blob> {
  const query = status ? `?${new URLSearchParams({ status }).toString()}` : ''
  return apiBlob(`/export/tasks.csv${query}`)
}
