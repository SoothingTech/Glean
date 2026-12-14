import { api, apiBlob } from './http'
import type {
  AiPlanApplyResponse,
  AiPlanPreviewResponse,
  AiPlanRollbackResponse,
  AiRollbackStatus,
  ArrangePoolResponse,
  MoveFeedbackSource,
  PlanItem,
  ScheduleArrangeMode,
  ScheduleHabitOverview,
  ScheduleHabitRefreshResult,
  SchedulePreference,
  SchedulePreferenceView,
} from '../types/api'

/** 区间内的当前方案 */
export function fetchPlans(from: string, to: string): Promise<PlanItem[]> {
  return api<PlanItem[]>({
    url: '/plans',
    method: 'get',
    params: { from, to },
  })
}

/** 快速规则排程（确定性 0 Token，立即生效；可选携带当前浏览区间以扩展排程视界） */
export function replan(from?: string, to?: string): Promise<PlanItem[]> {
  const params: Record<string, string> = {}
  if (from) params.from = from
  if (to) params.to = to
  return api<PlanItem[]>({
    url: '/plans/replan',
    method: 'post',
    params: Object.keys(params).length > 0 ? params : undefined,
  })
}

/** 单条重新排程：仅调整该条方案到下一个可用空闲时段，不扰动其他日程 */
export function replanSingle(planId: string): Promise<PlanItem> {
  return api<PlanItem>({ url: `/plans/${planId}/replan`, method: 'post' })
}

/** 改期/调时长：If-Match 版本号，冲突时后端返回 E5003；可选携带隐性习惯反馈来源 */
export function movePlan(
  planId: string,
  version: number,
  start: string,
  end: string,
  feedbackSource?: MoveFeedbackSource,
): Promise<PlanItem> {
  const params: Record<string, string> = { start, end }
  if (feedbackSource) params.feedbackSource = feedbackSource
  return api<PlanItem>({
    url: `/plans/${planId}/move`,
    method: 'post',
    params,
    headers: { 'If-Match': String(version) },
  })
}

// ---------- V18 显性排程设定（独立于大模型，同时驱动规则与 AI 排程） ----------

/** 读取用户显性排程设定与系统默认值 */
export function fetchSchedulePreferences(): Promise<SchedulePreferenceView> {
  return api<SchedulePreferenceView>({
    url: '/plans/preferences',
    method: 'get',
  })
}

/** 保存用户显性排程设定 */
export function saveSchedulePreferences(pref: SchedulePreference): Promise<SchedulePreferenceView> {
  return api<SchedulePreferenceView>({
    url: '/plans/preferences',
    method: 'put',
    data: pref,
  })
}

/** 一键恢复系统默认排程设定 */
export function resetSchedulePreferences(): Promise<SchedulePreferenceView> {
  return api<SchedulePreferenceView>({
    url: '/plans/preferences/reset',
    method: 'post',
  })
}

// ---------- V18 日程安排工作台统一端点（RULE 0 Token / AI 通用） ----------

/** 查询指定时间范围内的待排池（弹性待办、已锁定固定日程、大模型就绪态、最近可撤回批次） */
export function fetchArrangePool(from?: string, to?: string): Promise<ArrangePoolResponse> {
  const params: Record<string, string> = {}
  if (from) params.from = from
  if (to) params.to = to
  return api<ArrangePoolResponse>({
    url: '/plans/arrange/pool',
    method: 'get',
    params: Object.keys(params).length > 0 ? params : undefined,
  })
}

export interface ArrangePreviewPayload {
  mode: ScheduleArrangeMode
  from?: string | null
  to?: string | null
  excludedTaskIds?: string[]
  instruction?: string | null
  mentionedTaskIds?: string[]
  unlockedFixedTaskIds?: string[]
}

export interface RefinePreviewPayload {
  previewId: string
  instruction?: string | null
  lockedTaskIds: string[]
  activeTempConstraints: string[]
  mentionedTaskIds?: string[]
}

/** 统一 Diff 预览（不落库，草案暂存 Redis 30 分钟；RULE 0 Token 毫秒返回，AI 支持自然语言指令与取消） */
export function previewArrangePlan(
  payload: ArrangePreviewPayload,
  signal?: AbortSignal,
): Promise<AiPlanPreviewResponse> {
  return api<AiPlanPreviewResponse>({
    url: '/plans/preview',
    method: 'post',
    data: {
      mode: payload.mode,
      from: payload.from ?? null,
      to: payload.to ?? null,
      excludedTaskIds: payload.excludedTaskIds ?? [],
      instruction: payload.instruction ?? null,
      mentionedTaskIds: payload.mentionedTaskIds ?? [],
      unlockedFixedTaskIds: payload.unlockedFixedTaskIds ?? [],
    },
    // AI 模式后端总预算默认 90s（glean.plan.ai.timeout-ms），客户端需留出余量
    timeout: payload.mode === 'AI' ? 100000 : 15000,
    signal,
  })
}

/** AI 智能排程多轮对话微调（基于 Redis 预览会话增量调整，支持锁定项、临时约束与 @任务引用） */
export function refineArrangePlan(
  payload: RefinePreviewPayload,
  signal?: AbortSignal,
): Promise<AiPlanPreviewResponse> {
  return api<AiPlanPreviewResponse>({
    url: '/plans/preview/refine',
    method: 'post',
    data: {
      previewId: payload.previewId,
      instruction: payload.instruction ?? null,
      lockedTaskIds: payload.lockedTaskIds,
      activeTempConstraints: payload.activeTempConstraints,
      mentionedTaskIds: payload.mentionedTaskIds ?? [],
    },
    timeout: 100000,
    signal,
  })
}

/** 事务应用预览方案（规则/AI 通用，先写批次快照再提交） */
export function applyArrangePlan(previewId: string): Promise<AiPlanApplyResponse> {
  return api<AiPlanApplyResponse>({
    url: '/plans/apply',
    method: 'post',
    data: { previewId },
  })
}

/** 查询最近一次可撤回的排程批次（规则/AI 通用） */
export function fetchLatestRollback(): Promise<AiRollbackStatus> {
  return api<AiRollbackStatus>({
    url: '/plans/rollback/latest',
    method: 'get',
  })
}

/** 一键撤回上次排程（规则/AI 通用） */
export function rollbackPlan(batchId?: string): Promise<AiPlanRollbackResponse> {
  return api<AiPlanRollbackResponse>({
    url: '/plans/rollback',
    method: 'post',
    data: batchId ? { batchId } : {},
  })
}

/** 查询排程习惯统计摘要与大模型就绪状态 */
export function fetchScheduleHabits(): Promise<ScheduleHabitOverview> {
  return api<ScheduleHabitOverview>({
    url: '/plans/habits',
    method: 'get',
  })
}

/** 手动触发一次轻量 AI 排程习惯提炼，受控写入用户信息库 */
export function refreshScheduleHabits(): Promise<ScheduleHabitRefreshResult> {
  return api<ScheduleHabitRefreshResult>({
    url: '/plans/habits/refresh',
    method: 'post',
    timeout: 100000,
  })
}

/** 导出日历（ICS）：只包含当前方案，UID=plan.id，重复导出幂等 */
export function exportPlansIcs(from: string, to: string): Promise<Blob> {
  const query = new URLSearchParams({ from, to }).toString()
  return apiBlob(`/export/plans.ics?${query}`)
}
