/** 后端统一响应包封：成功 {"code":"0","data":...}，失败 {"code":"E5xxx","message":"..."} */
export interface ApiEnvelope<T> {
  code: string
  data: T
}

export interface ApiErrorBody {
  code: string
  message: string
}

export interface Tokens {
  accessToken: string
  refreshToken: string
  expiresIn: number
}

export interface Me {
  userId: string
  deviceId: string
  lvl: number
}

export type ConsentLevel = 'L0' | 'L1' | 'L2' | 'L3'

export interface ConsentScope {
  notifyApps?: string[]
  qqGroups?: string[]
  quietHours?: string[]
  autoScheduleMode?: string
}

export interface ConsentView {
  level: ConsentLevel
  scope: ConsentScope
  grantedAt: string
  revokedAt: string | null
  updatedAt: string
}

export interface ConsentUpdateResult {
  level: ConsentLevel
  revoked: { groups: number; apps: number }
  effectiveAt: string
}

export interface DeviceView {
  id: string
  platform: string | null
  lastSeenAt: string
  revokedAt: string | null
  online: boolean
}

/** GET /api/v1/ingest/external/status */
export interface ExternalStatusView {
  available: boolean
  ocrReady: boolean
  asrReady: boolean
  baseUrl: string
  message: string
}

export interface AuditItem {
  id: string
  action: string
  payload: Record<string, unknown>
  createdAt: string
}

export interface AuditPage {
  items: AuditItem[]
  nextCursor: string | null
}

export type SourceType = 'QQ' | 'QQ_OFFICIAL' | 'WECHAT' | 'MANUAL' | 'NOTIFY'

export interface IngestResult {
  messageId: string | null
  deduped: boolean
  prefiltered: boolean
  accepted: boolean
  sourceId: SourceType
  fingerprint: string | null
  truncated: boolean
  attachmentKey: string | null
  matchedKeywords: string[]
  reason: string | null
}

export interface ManualIngestResult extends IngestResult {
  total: number
  acceptedCount: number
  dedupedCount: number
  prefilterDroppedCount: number
  items: IngestResult[]
}

export interface ScreenshotChatTurn {
  speaker: string | null
  content: string
  side: 'LEFT' | 'RIGHT'
}

export interface ScreenshotOcrResult {
  index: number
  filename: string
  sizeBytes: number
  recognized: boolean
  complete: boolean
  chatType: 'GROUP' | 'PRIVATE' | 'UNKNOWN'
  chatTypeLabel: string
  conversationName: string | null
  sender: string | null
  speakers: string[]
  dialogueContent: string
  rawText: string
  messages: ScreenshotChatTurn[]
  missingFields: string[]
  summary: string
}

export interface ScreenshotBatchOcrResponse {
  items: ScreenshotOcrResult[]
  merged: ScreenshotOcrResult
}

export interface BatchIngestResult {
  total: number
  acceptedCount: number
  dedupedCount: number
  prefilterDroppedCount: number
  scopeFilteredCount: number
  items: IngestResult[]
}

export interface SourceStatusView {
  sourceId: SourceType
  label: string
  requiredLevel: ConsentLevel
  authorized: boolean
  online: boolean
  status: 'CONNECTED' | 'READY' | 'DISABLED' | 'UNAUTHORIZED' | 'ONLINE' | 'OFFLINE'
  statusMessage: string
  whitelistCount: number | null
  fragmentCount: number
  lastMessageAt: string | null
  lastHeartbeatAt: string | null
}

export interface MessageFragment {
  id: string
  userId: string
  sourceId: SourceType
  conversationId: string | null
  senderId: string | null
  text: string
  fingerprint: string
  attachmentKey: string | null
  prefiltered: boolean
  truncated: boolean
  metadata: Record<string, unknown>
  capturedAt: string
  createdAt: string
}

export interface FragmentPageView {
  items: MessageFragment[]
  nextCursor: string | null
}

export interface IngestStatsView {
  totalFragments: number
  acceptedFragments: number
  prefilterDroppedFragments: number
  encryptedAttachments: number
  pendingRetries: number
  prefilterEnabled: boolean
}

export interface LexiconItemView {
  id: string
  word: string
  synonyms: string[]
  taskType: string
  weight: number
}

export interface PrefilterPreviewResult {
  hit: boolean
  matchedKeywords: string[]
  suggestedType: string | null
  score: number
}

/** POST /api/v1/ai/preview：AI 处理预览（不落库） */
export interface AiPreviewResult {
  previewId: string | null
  type: string | null
  typeLabel: string | null
  title: string | null
  windowStart: string | null
  windowEnd: string | null
  deadline: string | null
  timePrecision: string
  place: string | null
  confidence: number
  evidence: Record<string, string>
  degradedReason: string | null
  modelUsed: boolean
  modelError: string | null
  promptVersion: string
}

/** 用户对 AI 预览结果的手工修改；提交时覆盖缓存/规则结果 */
export interface AiPreviewOverride {
  title: string | null
  type: string | null
  windowStart: string | null
  windowEnd: string | null
  deadline: string | null
  timePrecision: string
  place: string | null
}

export interface AsrTranscribeResult {
  text: string
  elapsedMs: number
  durationSeconds?: number | null
}

export interface RetryItemView {
  id: string
  sourceId: SourceType
  errorCode: string | null
  errorMessage: string | null
  retryCount: number
  maxRetries: number
  status: 'PENDING' | 'SUCCEEDED' | 'DEAD'
  nextRetryAt: string
  createdAt: string
}

/** 排程方案（GET /api/v1/plans） */
export interface PlanItem {
  id: string
  taskId: string
  title: string | null
  start: string
  end: string
  reason: string | null
  solver: string
  version: number
  taskType?: string | null
  taskTypeLabel?: string | null
  deadline?: string | null
  place?: string | null
  taskStatus?: TaskStatus | null
  taskVersion?: number | null
  sourceSnippet?: string | null
}

/** 日历投影条目（GET /api/v1/views/calendar），用于顶部全天/DDL 横条补充 */
export interface CalendarProjectionItem {
  taskId: string
  title: string
  type: string | null
  status: TaskStatus
  start: string
  end: string
  deadline: string | null
  confidence: number
  reason: string | null
}

// ===== 视图聚合与任务写路径（#50 / #52 / #34）=====

export interface ViewRange {
  from: string
  to: string
}

/** 视图统一外壳：{ kind, range, items, nextCursor } */
export interface ViewShell<T> {
  kind: 'card' | 'calendar' | string
  range: ViewRange | null
  items: T[]
  nextCursor: string | null
}

export type TaskStatus =
  | 'CANDIDATE'
  | 'PENDING_CONFIRM'
  | 'CONFIRMED'
  | 'SCHEDULED'
  | 'DONE'
  | 'CANCELLED'
  | 'EXPIRED'

/** 收件箱条目的来源渠道（由消息片段投影；老数据可能整体缺失） */
export interface InboxSource {
  sourceType: string | null
  channelLabel: string | null
  conversation: string | null
  appName: string | null
  sentAt: string | null
}

/** 与待办重叠的已有日程（P4） */
export interface PlanConflict {
  planId: string
  taskId: string
  title: string
  start: string
  end: string
}

/** 冲突顺延建议时段（P4） */
export interface SuggestedSlot {
  start: string
  end: string
  label: string
}

/** 多渠道合并来源条目（P6，含主任务最初的原始消息） */
export interface InboxMergedSource {
  messageId: string
  primary: boolean
  sender: string | null
  sourceText: string | null
  source: InboxSource | null
  capturedAt: string | null
}

/** 收件箱 7 天历史记录条目（P5，GET /api/v1/views/inbox/history） */
export interface InboxHistoryItem {
  taskId: string
  title: string
  type: string | null
  typeLabel: string | null
  currentStatus: TaskStatus
  currentStatusLabel: string
  historyKind: 'AUTO' | 'HANDLED'
  action: string
  actionAt: string
  windowStart: string | null
  windowEnd: string | null
  deadline: string | null
  sourceText: string | null
  source: InboxSource | null
  version: number
  canReopen: boolean
  canRemoveFromPlan: boolean
}

/**
 * 收件箱条目（GET /api/v1/views/inbox）。
 * 问号字段为收件箱重构（P2/P4/P6）新增：旧后端/老数据可能没有，前端必须降级展示。
 */
export interface InboxItem {
  taskId: string
  title: string
  type: string | null
  status: TaskStatus
  confidence: number
  windowStart: string | null
  windowEnd: string | null
  deadline: string | null
  evidence: Record<string, unknown>
  sourceText: string | null
  version: number
  createdAt: string
  typeLabel?: string | null
  timePrecision?: string | null
  degradedReason?: string | null
  placeName?: string | null
  placeText?: string | null
  /** 消息原始发送者（片段 senderId） */
  sender?: string | null
  /** 用户补充的发件人身份，优先于 sender 展示 */
  senderLabel?: string | null
  note?: string | null
  source?: InboxSource | null
  /** 拦截原因编码，见 utils/inboxLabels.ts REASON_META */
  reasons?: string[] | null
  /** 精确日程冲突列表（P4，仅日程形态有值） */
  conflicts?: PlanConflict[] | null
  /** 空闲顺延时段建议（P4） */
  suggestedSlots?: SuggestedSlot[] | null
  /** 合并来源总数（P6，含主任务原始消息） */
  mergedCount?: number | null
  /** 合并来源明细（P6，含主任务原始消息） */
  mergedSources?: InboxMergedSource[] | null
}

/** PATCH /tasks/{id} 可编辑字段；clear 列出要清空的字段（null 表示不改） */
export interface TaskPatchBody {
  title?: string
  type?: string
  windowStart?: string
  windowEnd?: string
  deadline?: string
  senderLabel?: string
  placeText?: string
  note?: string
  clear?: Array<'windowStart' | 'windowEnd' | 'deadline' | 'senderLabel' | 'placeText' | 'note'>
}

/** 自动入程档位（consent.scope.autoScheduleMode） */
export type AutoScheduleMode = 'CONSERVATIVE' | 'BALANCED' | 'AGGRESSIVE'

export interface AutoScheduleView {
  mode: AutoScheduleMode
  updatedAt: string | null
}

/** 任务详情（写路径返回） */
export interface TaskDetail {
  id: string
  title: string
  type: string | null
  typeLabel: string | null
  windowStart: string | null
  windowEnd: string | null
  deadline: string | null
  placeId: string | null
  confidence: number
  status: TaskStatus
  statusLabel: string
  evidence: Record<string, unknown>
  sourceMessageId: string
  source: unknown
  degradedReason: string | null
  version: number
  createdAt: string
  updatedAt: string
}

/** 字段级证据区间：span 以「码位」计，与原文一致 */
export interface EvidenceSpan {
  span: [number, number]
  text: string
}

export interface ConfidenceExplainNode {
  value: number
  weight: number
  contribution: number
}

/** 判读依据：字段区间 + 置信度明细（#33 起才有后者） */
export interface TaskEvidence {
  type?: EvidenceSpan
  title?: EvidenceSpan
  time?: EvidenceSpan
  place?: EvidenceSpan
  degraded?: boolean
  degradedReason?: string
  confidenceTotal?: number
  confidenceParts?: Record<string, number>
  confidencePartsUsed?: string[]
  confidenceExplain?: Record<string, ConfidenceExplainNode>
  extractTrace?: { rule: string; prompt: string; modelUsed: boolean }
}

export interface TaskSourceDetail {
  messageId: string
  text: string
  capturedAt: string | null
  conversationId?: string | null
  sourceType: string | null
  channelLabel?: string | null
  conversationName?: string | null
  appName?: string | null
  sender?: string | null
}

export interface TaskDetailFull {
  id: string
  title: string
  type: string | null
  typeLabel: string | null
  windowStart: string | null
  windowEnd: string | null
  deadline: string | null
  placeId: string | null
  placeName?: string | null
  placeText?: string | null
  senderLabel?: string | null
  note?: string | null
  confidence: number
  status: TaskStatus
  statusLabel: string
  timePrecision: string | null
  evidence: TaskEvidence
  degradedReason: string | null
  sourceMessageId: string
  source: TaskSourceDetail | null
  version: number
  createdAt: string
  updatedAt: string
}

/** 任务修订记录（GET /tasks/{id}/revisions） */
export interface TaskRevisionItem {
  id: string
  taskId: string
  version: number
  action: string
  before: Record<string, unknown>
  after: Record<string, unknown>
  actor: string | null
  createdAt: string
}

/** QQ 官方机器人登录状态（采集页 QQBot 页签） */
export interface QqOfficialLoginView {
  loggedIn: boolean
  /** 凭据来源：页面登录 / 环境变量 / 无 */
  mode: 'PAGE' | 'ENV' | 'NONE'
  appId: string | null
  appSecretHint: string | null
  bindPhone: string | null
  state: 'DISCONNECTED' | 'CONNECTING' | 'ONLINE' | 'FAILED'
  botName: string | null
  lastError: string | null
  updatedAt: string | null
}

/** 本机大模型配置（GET /api/v1/llm/config） */
export interface LlmConfigView {
  enabled: boolean
  provider: string
  baseUrl: string
  model: string
  hasApiKey: boolean
  apiKeyHint: string | null
  temperature: number
  maxOutputTokens: number
  jsonMode: boolean
  /** LOCAL = 本机文件，ENV = 服务端环境变量，NONE = 未配置 */
  source: 'LOCAL' | 'ENV' | 'NONE'
  configPath: string
  updatedAt: string | null
}

/** PUT /api/v1/llm/config 请求；apiKey 省略/留空表示保留已保存的 Key */
export interface LlmConfigUpdate {
  enabled: boolean
  provider: string
  baseUrl: string
  model: string
  apiKey?: string
  temperature: number
  maxOutputTokens: number
  jsonMode: boolean
}

/** POST /api/v1/llm/test 结果 */
export interface LlmTestResult {
  ok: boolean
  latencyMs: number
  model: string
  message: string
}

export type UserProfileCategory = 'IDENTITY' | 'PLACE' | 'SCHEDULE' | 'PREFERENCE' | 'OTHER'

/** 用户信息库条目（GET /api/v1/profile） */
export interface UserProfileEntry {
  id: string
  category: UserProfileCategory
  content: string
  updatedAt: string | null
}

/** 用户信息库：仅在本机保存，LLM 启用后才可用 */
export interface UserProfileView {
  enabled: boolean
  /** 后端当前大模型是否可用；前端另用已保存的 LLM 配置做即时禁用 */
  available: boolean
  entries: UserProfileEntry[]
  storagePath: string
  updatedAt: string | null
}

export interface UserProfileUpdate {
  enabled: boolean
  entries: Array<{
    id?: string
    category: UserProfileCategory
    content: string
  }>
}


