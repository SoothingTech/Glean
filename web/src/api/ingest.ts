import { api, apiBlob } from './http'
import type {
  AiPreviewOverride,
  AiPreviewResult,
  AsrTranscribeResult,
  BatchIngestResult,
  ExternalStatusView,
  FragmentPageView,
  IngestResult,
  IngestStatsView,
  LexiconItemView,
  ManualIngestResult,
  MessageFragment,
  PrefilterPreviewResult,
  QqOfficialLoginView,
  RetryItemView,
  ScreenshotBatchOcrResponse,
  SourceStatusView,
  SourceType,
} from '../types/api'

export function analyzeScreenshots(formData: FormData): Promise<ScreenshotBatchOcrResponse> {
  return api({
    url: '/ingest/ocr/analyze',
    method: 'post',
    data: formData,
    timeout: 90000,
  })
}

export function transcribeAudio(formData: FormData): Promise<AsrTranscribeResult> {
  return api({
    url: '/ingest/asr/transcribe',
    method: 'post',
    data: formData,
    timeout: 600000,
  })
}

/** 外部 OCR/ASR 服务健康状态 */
export function fetchExternalStatus(): Promise<ExternalStatusView> {
  return api({ url: '/ingest/external/status', method: 'get', timeout: 8000 })
}

export function ingestManualJson(
  payload: {
    text: string
    channel?: string
    conversationId?: string
    senderId?: string
    capturedAt?: string
    clientRequestId?: string
    aiPreviewId?: string
    aiPreviewOverride?: AiPreviewOverride
  },
  idempotencyKey?: string,
): Promise<ManualIngestResult> {
  return api({
    url: '/ingest/manual',
    method: 'post',
    data: payload,
    headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : undefined,
  })
}

export function ingestManualMultipart(
  formData: FormData,
  idempotencyKey?: string,
): Promise<ManualIngestResult> {
  return api({
    url: '/ingest/manual',
    method: 'post',
    data: formData,
    timeout: 90000,
    headers: idempotencyKey ? { 'Idempotency-Key': idempotencyKey } : undefined,
  })
}

export function ingestNotificationBatch(
  items: Array<{
    appPackage: string
    appName?: string
    title?: string
    text: string
    senderId?: string
    notificationId?: string
    capturedAt?: string
  }>,
  clientRequestId?: string,
): Promise<BatchIngestResult> {
  return api({
    url: '/ingest/notification',
    method: 'post',
    data: { items, clientRequestId },
    headers: clientRequestId ? { 'Idempotency-Key': clientRequestId } : undefined,
  })
}

export function ingestQqOneBot(payload: {
  post_type?: string
  message_type?: string
  group_id?: string
  user_id?: string
  message_id?: string
  raw_message?: string
  self_id?: string
}): Promise<IngestResult> {
  return api({ url: '/ingest/bot/qq', method: 'post', data: payload })
}

/** QQ 官方机器人登录状态（采集页 QQBot 页签） */
export function fetchQqOfficialLogin(): Promise<QqOfficialLoginView> {
  return api({ url: '/ingest/qq-official', method: 'get' })
}

/**
 * 登录 QQBot：AppID/AppSecret 只上行不回显；成功后网关立即重连。
 * 平台校验失败返回 E1006，网络不可达时凭据仍会保存，失败原因见 state/lastError。
 */
export function loginQqOfficial(payload: {
  appId: string
  appSecret: string
  bindPhone?: string
}): Promise<QqOfficialLoginView> {
  return api({ url: '/ingest/qq-official/login', method: 'post', data: payload, timeout: 20000 })
}

/** 退出登录：删除服务端凭据并断开 Gateway */
export function logoutQqOfficial(): Promise<QqOfficialLoginView> {
  return api({ url: '/ingest/qq-official/logout', method: 'post' })
}

/** 手动重连：沿用已保存的页面凭据或环境变量凭据 */
export function reconnectQqOfficial(): Promise<QqOfficialLoginView> {
  return api({ url: '/ingest/qq-official/reconnect', method: 'post' })
}

export function ingestWeChatILink(payload: {
  msgid?: string
  from_user?: string
  room_id?: string
  content?: string
  msg_type?: string
}): Promise<IngestResult> {
  return api({ url: '/ingest/bot/wechat', method: 'post', data: payload })
}

export function dispatchSource(payload: {
  sourceType: string
  text: string
  conversationId?: string
  senderId?: string
}): Promise<IngestResult> {
  return api({ url: '/ingest/dispatch', method: 'post', data: payload })
}

export function listIngestSources(): Promise<SourceStatusView[]> {
  return api({ url: '/ingest/sources', method: 'get' })
}

export function updateIngestSourceStatus(
  sourceId: SourceType,
  online: boolean,
  note?: string,
): Promise<SourceStatusView> {
  return api({
    url: `/ingest/sources/${sourceId}/status`,
    method: 'put',
    data: { online, note },
  })
}

export function listFragments(params: {
  sourceId?: SourceType | ''
  prefiltered?: boolean | ''
  cursor?: string
  limit?: number
}): Promise<FragmentPageView> {
  const query: Record<string, unknown> = { limit: params.limit ?? 15 }
  if (params.sourceId) query.sourceId = params.sourceId
  if (params.prefiltered !== '' && params.prefiltered !== undefined) {
    query.prefiltered = params.prefiltered
  }
  if (params.cursor) query.cursor = params.cursor
  return api({ url: '/ingest/fragments', method: 'get', params: query })
}

export function getFragment(id: string): Promise<MessageFragment> {
  return api({ url: `/ingest/fragments/${encodeURIComponent(id)}`, method: 'get' })
}

export function deleteFragment(id: string): Promise<void> {
  return api({ url: `/ingest/fragments/${encodeURIComponent(id)}`, method: 'delete' })
}

export function fetchAttachmentBlob(fragmentId: string, index = 0): Promise<Blob> {
  return apiBlob(`/ingest/attachments/${encodeURIComponent(fragmentId)}?index=${index}`)
}

export function fetchIngestStats(): Promise<IngestStatsView> {
  return api({ url: '/ingest/stats', method: 'get' })
}

export function listLexicon(): Promise<LexiconItemView[]> {
  return api({ url: '/ingest/lexicon', method: 'get' })
}

export function previewPrefilter(text: string): Promise<PrefilterPreviewResult> {
  return api({ url: '/ingest/prefilter/preview', method: 'post', data: { text } })
}

/** AI 处理：同步抽取预览，不落库；确认后再调用提交采集 */
export function previewAiExtraction(payload: {
  text: string
  capturedAt?: string
}): Promise<AiPreviewResult> {
  return api({ url: '/ai/preview', method: 'post', data: payload, timeout: 30000 })
}

export function listRetries(): Promise<RetryItemView[]> {
  return api({ url: '/ingest/retries', method: 'get' })
}

export function retryIngest(id: string): Promise<IngestResult> {
  return api({ url: `/ingest/retries/${encodeURIComponent(id)}/retry`, method: 'post' })
}
