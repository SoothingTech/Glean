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

export type SourceType = 'QQ' | 'WECHAT' | 'MANUAL' | 'NOTIFY'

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
  status: 'ONLINE' | 'OFFLINE' | 'UNAUTHORIZED'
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
}
