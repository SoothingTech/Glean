import { api, apiBlob } from './http'
import type {
  AsrTranscribeResult,
  BatchIngestResult,
  FragmentPageView,
  IngestResult,
  IngestStatsView,
  LexiconItemView,
  ManualIngestResult,
  MessageFragment,
  PrefilterPreviewResult,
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
    timeout: 90000,
  })
}

export function ingestManualJson(
  payload: {
    text: string
    channel?: string
    conversationId?: string
    senderId?: string
    capturedAt?: string
    clientRequestId?: string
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

export function listRetries(): Promise<RetryItemView[]> {
  return api({ url: '/ingest/retries', method: 'get' })
}

export function retryIngest(id: string): Promise<IngestResult> {
  return api({ url: `/ingest/retries/${encodeURIComponent(id)}/retry`, method: 'post' })
}
