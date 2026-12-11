<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  analyzeScreenshots,
  deleteFragment,
  dispatchSource,
  fetchAttachmentBlob,
  fetchExternalStatus,
  fetchIngestStats,
  ingestManualJson,
  ingestManualMultipart,
  ingestNotificationBatch,
  ingestQqOneBot,
  ingestWeChatILink,
  listFragments,
  listIngestSources,
  listLexicon,
  listRetries,
  previewPrefilter,
  retryIngest,
  transcribeAudio,
  updateIngestSourceStatus,
} from '@/api/ingest'
import { notifyError } from '@/api/http'
import FragmentGallery from '@/components/FragmentGallery.vue'
import { CONSENT_LEVEL_LABELS, SOURCE_TYPE_META } from '@/constants/enums'
import { useAuthStore } from '@/stores/auth'
import { useClientConfigStore } from '@/stores/clientConfig'
import { copyToClipboard, formatDateTime } from '@/utils/format'
import { isImageFragment } from '@/utils/attachments'
import type {
  BatchIngestResult,
  ConsentLevel,
  ExternalStatusView,
  IngestResult,
  IngestStatsView,
  LexiconItemView,
  ManualIngestResult,
  MessageFragment,
  PrefilterPreviewResult,
  RetryItemView,
  ScreenshotBatchOcrResponse,
  ScreenshotChatTurn,
  SourceStatusView,
  SourceType,
} from '@/types/api'

const MAX_IMAGES = 5
// 上限来自 /config/client（后端 glean.ingest.max-*-mb），前端不再写死；
// 拉取失败或未声明时回落到与后端默认值一致的 10 / 20 MB
const clientConfig = useClientConfigStore()
const maxImageMb = computed(() => clientConfig.limit('maxAttachmentMb', 10))
const maxAudioMb = computed(() => clientConfig.limit('maxAudioMb', 20))
const maxImageBytes = computed(() => maxImageMb.value * 1024 * 1024)
const maxAudioBytes = computed(() => maxAudioMb.value * 1024 * 1024)

type TabKey = 'manual' | 'qq' | 'wechat' | 'notify'

interface UploadedThumb {
  id: string
  file: File
  thumbUrl: string
}

interface ChannelConfig {
  tab: TabKey
  sourceId: SourceType
  label: string
  levelBadge: string
  fallbackRequired: ConsentLevel
  desc: string
  techSpecs: Array<{ label: string; value: string }>
}

const CHANNEL_CONFIGS: ChannelConfig[] = [
  {
    tab: 'manual',
    sourceId: 'MANUAL',
    label: '手动投递',
    levelBadge: 'L1',
    fallbackRequired: 'L1',
    desc: '文本粘贴、截图 OCR 识别（默认存图）与语音转写',
    techSpecs: [
      { label: '投递接口', value: 'POST /api/v1/ingest/manual' },
      { label: 'OCR 分析', value: 'POST /api/v1/ingest/ocr/analyze' },
      { label: '语音转写', value: 'POST /api/v1/ingest/asr/transcribe' },
      { label: '图片留存', value: 'L1 起默认加密留存 1–5 张原图' },
    ],
  },
  {
    tab: 'qq',
    sourceId: 'QQ',
    label: 'QQ 机器人',
    levelBadge: 'L2',
    fallbackRequired: 'L2',
    desc: '接入 OneBot 11 群聊与单聊消息，支持群白名单过滤',
    techSpecs: [
      { label: 'HTTP 回调', value: 'POST /api/v1/ingest/bot/qq' },
      { label: '反向 WS', value: '/ws/onebot' },
    ],
  },
  {
    tab: 'wechat',
    sourceId: 'WECHAT',
    label: '微信 iLink',
    levelBadge: 'L2',
    fallbackRequired: 'L2',
    desc: '适配 ClawBot / iLink 通道消息回调，支持按 msgid 幂等去重',
    techSpecs: [{ label: 'HTTP 回调', value: 'POST /api/v1/ingest/bot/wechat' }],
  },
  {
    tab: 'notify',
    sourceId: 'NOTIFY',
    label: '通知栏上报',
    levelBadge: 'L3',
    fallbackRequired: 'L3',
    desc: '接收通知栏批量上报（单批 ≤ 50 条），按包名白名单过滤',
    techSpecs: [{ label: '批量接口', value: 'POST /api/v1/ingest/notification' }],
  },
]

const MANUAL_CHANNELS: Array<{ value: 'TEXT' | 'OCR' | 'VOICE'; label: string }> = [
  { value: 'TEXT', label: '文本粘贴' },
  { value: 'OCR', label: '截图识别' },
  { value: 'VOICE', label: '语音转写' },
]

const MANUAL_PRESETS = [
  {
    label: '示例：取快递（高置信）',
    text: '周五下午三点前到菜鸟驿站取下快递，取件码 8-2-1234',
    senderId: '13800001234',
  },
  {
    label: '示例：缴宿舍电费',
    text: '本周五前交宿舍 3 栋电费 50 元，逾期断电',
    senderId: '宿管阿姨',
  },
  {
    label: '示例：图书馆还书',
    text: '借阅到期提醒：请于明天 17:00 前到中心图书馆归还《操作系统概念》',
    senderId: '图书馆系统',
  },
  {
    label: '示例：普通闲聊（将被过滤）',
    text: '哈哈哈哈今天天气真不错，晚上吃啥',
    senderId: '室友',
  },
]

const auth = useAuthStore()
const router = useRouter()

const howItWorksVisible = ref(false)
const activeTab = ref<TabKey>('manual')
const sources = ref<SourceStatusView[]>([])
const stats = ref<IngestStatsView | null>(null)
const lexicon = ref<LexiconItemView[]>([])
const retries = ref<RetryItemView[]>([])
const externalStatus = ref<ExternalStatusView | null>(null)
const checkingExternal = ref(false)

const fragments = ref<MessageFragment[]>([])
const fragmentCursor = ref<string | null>(null)
const loadingFragments = ref(true)
const loadingMoreFragments = ref(false)
const filterSource = ref<SourceType | ''>('')
const filterPrefiltered = ref<boolean | ''>('')
const expandedFingerprints = ref<Record<string, boolean>>({})

const lastResult = ref<ManualIngestResult | IngestResult | null>(null)
const lastBatchResult = ref<BatchIngestResult | null>(null)
const prefilterPreview = ref<PrefilterPreviewResult | null>(null)

// 手动投递表单（按 channel 隔离各子模块）
const manualForm = reactive({
  channel: 'TEXT' as 'TEXT' | 'OCR' | 'VOICE',
  text: '',
  senderId: '',
  conversationId: '',
})

// 仅用于「截图识别 (OCR)」模式：所有图片归属到一起，作为单次提交内容
const uploadedImages = ref<UploadedThumb[]>([])
const mergedOcr = reactive({
  chatType: 'OTHER' as 'GROUP' | 'PRIVATE' | 'OTHER',
  conversationName: '',
  sender: '',
  remark: '',
  dialogueContent: '',
  fallbackText: '',
  messages: [] as ScreenshotChatTurn[],
  recognized: false,
})
const fileInputRef = ref<HTMLInputElement | null>(null)
const audioInputRef = ref<HTMLInputElement | null>(null)
const analyzingImages = ref(false)
const transcribingAudio = ref(false)
const submittingManual = ref(false)
const speechSupported =
  typeof window !== 'undefined' &&
  ('SpeechRecognition' in window || 'webkitSpeechRecognition' in window)
const listening = ref(false)

interface SpeechResultLike {
  readonly isFinal: boolean
  readonly length: number
  [index: number]: { transcript: string }
}

interface SpeechEventLike {
  readonly resultIndex: number
  readonly results: ArrayLike<SpeechResultLike>
}

interface SpeechRecognitionLike {
  lang: string
  continuous: boolean
  interimResults: boolean
  onresult: ((ev: SpeechEventLike) => void) | null
  onerror: ((ev: { error?: string }) => void) | null
  onend: (() => void) | null
  start: () => void
  stop: () => void
}

type SpeechCtor = new () => SpeechRecognitionLike

let speechRecognition: SpeechRecognitionLike | null = null
let speechBaseText = ''
let speechFinalText = ''
let speechInterimText = ''
/** 手动编辑后忽略该序号之前的旧识别结果，避免删掉的文字被回填 */
let speechIgnoreBeforeIndex = 0
let speechResultCount = 0
let speechRestartTimer: ReturnType<typeof setTimeout> | null = null

// QQ OneBot 表单
const qqForm = reactive({
  messageType: 'group',
  groupId: '123456789',
  userId: '20260001',
  messageId: '',
  rawMessage: '[CQ:at,qq=10001] 周五下午三点前到菜鸟驿站取快递，取件码 8-2-1234',
})
const submittingQq = ref(false)

// 微信 iLink 表单
const wechatForm = reactive({
  roomId: 'wx_dorm_302',
  fromUser: 'wxid_monitor',
  msgid: '',
  content: '本周五前记得交宿舍电费 50 元，别忘了',
})
const submittingWechat = ref(false)

// 通知栏批量上报表单
const notifyItems = ref([
  {
    appPackage: 'com.tencent.mm',
    appName: '微信',
    title: '辅导员通知',
    text: '下周一上午九点前到校医院预约体检',
    senderId: '13800001234',
  },
  {
    appPackage: 'com.taobao.taobao',
    appName: '淘宝',
    title: '菜鸟裹裹',
    text: '您的快递已到南区菜鸟驿站，取件码 6-1-4092，请今天 21:00 前取件',
    senderId: 'cainiao',
  },
  {
    appPackage: 'com.tencent.mm',
    appName: '微信',
    title: '闲聊群',
    text: '哈哈哈哈收到谢谢',
    senderId: 'friend',
  },
])
const submittingNotify = ref(false)

// 附件/截图预览弹窗
const previewVisible = ref(false)
const previewUrl = ref<string | null>(null)
const previewTitle = ref('')
const previewIsImage = ref(true)

const sourceMap = computed(() => {
  const map: Partial<Record<SourceType, SourceStatusView>> = {}
  for (const s of sources.value) {
    map[s.sourceId] = s
  }
  return map
})

const activeChannelConfig = computed(
  () => CHANNEL_CONFIGS.find((c) => c.tab === activeTab.value) ?? CHANNEL_CONFIGS[0],
)

const activeSourceStatus = computed<SourceStatusView | null>(
  () => sourceMap.value[activeChannelConfig.value.sourceId] ?? null,
)

const lexiconGroups = computed(() => {
  const groups: Record<string, LexiconItemView[]> = {}
  for (const item of lexicon.value) {
    if (!groups[item.taskType]) groups[item.taskType] = []
    groups[item.taskType].push(item)
  }
  return groups
})

const currentLevelSummary = computed(() => {
  if (!auth.level) return '读取中'
  return `${auth.level} · ${CONSENT_LEVEL_LABELS[auth.level] ?? ''}`
})

const mergedMissingFields = computed(() => {
  if (uploadedImages.value.length === 0 || analyzingImages.value) return [] as string[]
  const missing: string[] = []
  if (mergedOcr.dialogueContent.trim().length < 2) missing.push('对话内容')
  if (mergedOcr.chatType !== 'OTHER' && !mergedOcr.conversationName.trim()) {
    missing.push(mergedOcr.chatType === 'PRIVATE' ? '私聊对象名称' : '群聊名称')
  }
  if (mergedOcr.chatType !== 'OTHER' && !mergedOcr.sender.trim()) {
    missing.push('发言者')
  }
  return missing
})

const isMergedOcrComplete = computed(
  () => uploadedImages.value.length > 0 && !analyzingImages.value && mergedMissingFields.value.length === 0,
)

/** 外部推理服务不可用/模型未就绪时给当前手动采集方式显示明确提示 */
const manualServiceWarning = computed(() => {
  if (manualForm.channel === 'TEXT') return ''
  const status = externalStatus.value
  if (!status) return ''
  if (!status.available) {
    return status.message || `外部推理服务未启动或无法连接（${status.baseUrl}）`
  }
  if (manualForm.channel === 'OCR' && !status.ocrReady) {
    return '外部推理服务已连接，但 OCR 引擎尚未就绪'
  }
  if (manualForm.channel === 'VOICE' && !status.asrReady) {
    return status.message || '外部推理服务已连接，但语音模型尚未就绪'
  }
  return ''
})

/** 状态未知时先放行，由实际请求返回 E1005；明确不可用时提前拦截 */
function externalReadyFor(kind: 'ocr' | 'asr'): boolean {
  const status = externalStatus.value
  if (!status) return true
  return status.available && (kind === 'ocr' ? status.ocrReady : status.asrReady)
}

function statusForConfig(cfg: ChannelConfig) {
  const src = sourceMap.value[cfg.sourceId]
  return {
    status: src?.status ?? 'UNAUTHORIZED',
    authorized: src?.authorized ?? false,
    online: src?.online ?? false,
    requiredLevel: src?.requiredLevel ?? cfg.fallbackRequired,
    fragmentCount: src?.fragmentCount ?? 0,
  }
}

function goToConsentTarget(level: ConsentLevel) {
  void router.push({ name: 'consent', query: { target: level } })
}

function selectManualChannel(channel: 'TEXT' | 'OCR' | 'VOICE') {
  if (channel !== 'VOICE' && listening.value) {
    stopSpeechInput()
  }
  manualForm.channel = channel
  void runPrefilterPreview()
}

async function onAudioFileChange(event: Event) {
  const target = event.target as HTMLInputElement
  const file = target.files?.[0]
  target.value = ''
  if (!file) return

  if (file.size === 0) {
    ElMessage.error('录音文件为空')
    return
  }
  if (file.size > maxAudioBytes.value) {
    ElMessage.error(`录音「${file.name}」超过 ${maxAudioMb.value} MB 限制，请压缩或裁剪后重试`)
    return
  }
  if (!file.type.startsWith('audio/') && !/\.(mp3|wav|m4a|aac|ogg|flac)$/i.test(file.name)) {
    ElMessage.error('请选择 MP3 / WAV / M4A 等常见音频文件')
    return
  }
  if (!externalReadyFor('asr')) {
    ElMessage.error(manualServiceWarning.value || '外部推理服务未启动或无法连接')
    await loadExternalStatus()
    return
  }

  transcribingAudio.value = true
  try {
    const fd = new FormData()
    fd.append('file', file)
    const res = await transcribeAudio(fd)
    if (!res.text?.trim()) {
      ElMessage.warning('未从录音中识别到有效语音内容，请尝试更清晰的音频或手动输入')
      return
    }
    manualForm.text = res.text.trim()
    await runPrefilterPreview()
    ElMessage.success(`语音转写完成（耗时 ${(res.elapsedMs / 1000).toFixed(1)}s），已回填文本框`)
  } catch (error) {
    notifyError(error)
    await loadExternalStatus()
  } finally {
    transcribingAudio.value = false
  }
}

function applyPreset(preset: (typeof MANUAL_PRESETS)[number]) {
  manualForm.text = preset.text
  manualForm.senderId = preset.senderId
  void runPrefilterPreview()
}

async function runPrefilterPreview() {
  const targetText =
    manualForm.channel === 'OCR' ? mergedOcr.dialogueContent.trim() : manualForm.text.trim()
  if (!targetText) {
    prefilterPreview.value = null
    return
  }
  try {
    prefilterPreview.value = await previewPrefilter(targetText)
  } catch {
    // 忽略预览失败
  }
}

function defaultOcrObjectName(chatType: 'GROUP' | 'PRIVATE' | 'OTHER'): string {
  if (chatType === 'GROUP') return '群聊1'
  if (chatType === 'PRIVATE') return '私聊对象1'
  return ''
}

/**
 * 用识别出的左右消息轮次重新生成对话文本：
 * 群聊/私聊左侧使用对象名称，右侧使用发言者名称（默认用户）；
 * “其它”不区分发言者，直接输出正文。
 * 修改名称后重跑此方法即可把新名称应用到本次识别的全部消息。
 */
function rebuildOcrDialogue() {
  if (mergedOcr.messages.length === 0) {
    mergedOcr.dialogueContent = mergedOcr.fallbackText
    return
  }
  const isOther = mergedOcr.chatType === 'OTHER'
  const leftLabel = isOther ? '' : mergedOcr.conversationName.trim()
  const rightLabel = isOther ? '' : mergedOcr.sender.trim()
  const lines: string[] = []
  for (const turn of mergedOcr.messages) {
    const content = turn.content.trim()
    if (!content) continue
    const label = turn.side === 'RIGHT' ? rightLabel : leftLabel
    lines.push(label ? `${label}：${content}` : content)
  }
  mergedOcr.dialogueContent = lines.join('\n')
}

function onOcrChatTypeChange(chatType: 'GROUP' | 'PRIVATE' | 'OTHER') {
  mergedOcr.conversationName = defaultOcrObjectName(chatType)
  if (chatType === 'OTHER') {
    // “其它”不展示发言者，统一回到默认值
    mergedOcr.sender = '用户'
  }
  rebuildOcrDialogue()
  void runPrefilterPreview()
}

watch(
  () => [mergedOcr.chatType, mergedOcr.conversationName, mergedOcr.sender, mergedOcr.remark],
  () => {
    if (mergedOcr.messages.length === 0) return
    rebuildOcrDialogue()
    void runPrefilterPreview()
  },
)

function resetMergedOcr() {
  mergedOcr.chatType = 'OTHER'
  mergedOcr.conversationName = ''
  mergedOcr.sender = ''
  mergedOcr.remark = ''
  mergedOcr.dialogueContent = ''
  mergedOcr.fallbackText = ''
  mergedOcr.messages = []
  mergedOcr.recognized = false
}

async function analyzeAllCurrentImages(showToast = true) {
  if (uploadedImages.value.length === 0) {
    resetMergedOcr()
    await runPrefilterPreview()
    return
  }

  analyzingImages.value = true
  try {
    const fd = new FormData()
    for (const item of uploadedImages.value) {
      fd.append('files', item.file)
    }
    const resp: ScreenshotBatchOcrResponse = await analyzeScreenshots(fd)
    const m = resp.merged
    mergedOcr.messages = m.messages ?? []
    mergedOcr.fallbackText = m.dialogueContent ?? ''
    mergedOcr.chatType = m.chatType === 'GROUP'
      ? 'GROUP'
      : m.chatType === 'PRIVATE'
        ? 'PRIVATE'
        : 'OTHER'
    mergedOcr.conversationName = defaultOcrObjectName(mergedOcr.chatType)
    mergedOcr.sender = '用户'
    mergedOcr.remark = ''
    mergedOcr.recognized = m.recognized
    rebuildOcrDialogue()

    if (showToast) {
      if (mergedMissingFields.value.length === 0) {
        ElMessage.success(`已合并识别 ${uploadedImages.value.length} 张截图，信息完整，可直接提交`)
      } else {
        ElMessage.warning(
          `已完成 ${uploadedImages.value.length} 张截图合并识别，当前缺少：${mergedMissingFields.value.join('、')}`,
        )
      }
    }
    await runPrefilterPreview()
  } catch (error) {
    resetMergedOcr()
    notifyError(error)
    await loadExternalStatus()
  } finally {
    analyzingImages.value = false
  }
}

async function addImages(incoming: File[]) {
  if (manualForm.channel !== 'OCR' || incoming.length === 0) return
  if (!externalReadyFor('ocr')) {
    ElMessage.error(manualServiceWarning.value || '外部推理服务未启动或无法连接')
    await loadExternalStatus()
    return
  }

  const validImages: File[] = []
  for (const f of incoming) {
    if (!f.type.startsWith('image/') && !/\.(png|jpe?g|webp|bmp|gif)$/i.test(f.name)) {
      ElMessage.error(`「${f.name}」不是支持的图片格式（支持 PNG/JPG/WEBP/BMP）`)
      continue
    }
    if (f.size === 0) {
      ElMessage.error(`「${f.name}」文件为空`)
      continue
    }
    if (f.size > maxImageBytes.value) {
      ElMessage.error(`图片「${f.name}」超过 ${maxImageMb.value} MB 限制，请压缩后重试`)
      continue
    }
    validImages.push(f)
  }
  if (validImages.length === 0) return

  const remaining = MAX_IMAGES - uploadedImages.value.length
  if (remaining <= 0) {
    ElMessage.warning(`一次最多上传 ${MAX_IMAGES} 张图片`)
    return
  }
  if (validImages.length > remaining) {
    ElMessage.warning(`一次最多上传 ${MAX_IMAGES} 张图片，已截取前 ${remaining} 张`)
  }
  const accepted = validImages.slice(0, remaining)
  for (const file of accepted) {
    uploadedImages.value.push({
      id: crypto.randomUUID(),
      file,
      thumbUrl: URL.createObjectURL(file),
    })
  }
  await analyzeAllCurrentImages(true)
}

function handleOcrPaste(e: ClipboardEvent) {
  if (manualForm.channel !== 'OCR') return
  const items = e.clipboardData?.items
  if (!items) return
  const pastedFiles: File[] = []
  for (const item of items) {
    if (item.type.startsWith('image/')) {
      const file = item.getAsFile()
      if (file) pastedFiles.push(file)
    }
  }
  if (pastedFiles.length > 0) {
    e.preventDefault()
    void addImages(pastedFiles)
  }
}

function onFileChange(event: Event) {
  const target = event.target as HTMLInputElement
  const selected = target.files ? Array.from(target.files) : []
  target.value = ''
  if (selected.length > 0) {
    void addImages(selected)
  }
}

function removeUploadedImage(id: string) {
  const idx = uploadedImages.value.findIndex((i) => i.id === id)
  if (idx >= 0) {
    URL.revokeObjectURL(uploadedImages.value[idx].thumbUrl)
    uploadedImages.value.splice(idx, 1)
  }
  void analyzeAllCurrentImages(false)
}

function clearAllImages() {
  for (const item of uploadedImages.value) {
    URL.revokeObjectURL(item.thumbUrl)
  }
  uploadedImages.value = []
  if (fileInputRef.value) fileInputRef.value.value = ''
  resetMergedOcr()
  void runPrefilterPreview()
}

function previewLocalThumb(item: UploadedThumb) {
  previewUrl.value = item.thumbUrl
  previewIsImage.value = true
  previewTitle.value = item.file.name || '截图预览'
  previewVisible.value = true
}

function joinSpeechText(left: string, right: string): string {
  const l = left.trim()
  const r = right.trim()
  if (!l) return r
  if (!r) return l
  return `${l} ${r}`
}

function scheduleSpeechRestart(rec: SpeechRecognitionLike, delay: number) {
  if (speechRestartTimer) clearTimeout(speechRestartTimer)
  speechRestartTimer = setTimeout(() => {
    speechRestartTimer = null
    if (!listening.value || speechRecognition !== rec) return
    try {
      rec.start()
    } catch {
      listening.value = false
      speechRecognition = null
      ElMessage.warning('麦克风已停止，请重新点击“麦克风实时听写”')
    }
  }, delay)
}

function stopSpeechInput(commit = true) {
  listening.value = false
  speechIgnoreBeforeIndex = 0
  speechResultCount = 0
  if (speechRestartTimer) {
    clearTimeout(speechRestartTimer)
    speechRestartTimer = null
  }
  const rec = speechRecognition
  speechRecognition = null
  if (rec) {
    try {
      rec.stop()
    } catch {
      // 已结束的识别实例再次 stop 可能抛错，忽略即可
    }
  }
  if (commit) {
    manualForm.text = joinSpeechText(speechBaseText, speechFinalText)
    speechBaseText = ''
    speechFinalText = ''
    void runPrefilterPreview()
  }
}

function startSpeechInput() {
  const win = window as unknown as {
    SpeechRecognition?: SpeechCtor
    webkitSpeechRecognition?: SpeechCtor
  }
  const Ctor = win.SpeechRecognition || win.webkitSpeechRecognition
  if (!Ctor) return

  const rec = new Ctor()
  speechRecognition = rec
  speechBaseText = manualForm.text.trim()
  speechFinalText = ''
  speechInterimText = ''
  speechIgnoreBeforeIndex = 0
  speechResultCount = 0
  rec.lang = 'zh-CN'
  rec.continuous = true
  rec.interimResults = true

  rec.onresult = (ev) => {
    if (speechRecognition !== rec) return
    speechResultCount = ev.results.length
    // 只处理编辑点之后的新结果；旧结果（含其 final 尾包）一律忽略
    const startIndex = Math.max(ev.resultIndex, speechIgnoreBeforeIndex)
    for (let i = startIndex; i < ev.results.length; i++) {
      const result = ev.results[i]
      if (!result?.isFinal) continue
      const transcript = result[0]?.transcript ?? ''
      if (transcript) {
        speechFinalText = joinSpeechText(speechFinalText, transcript)
      }
    }
    let interim = ''
    for (let i = speechIgnoreBeforeIndex; i < ev.results.length; i++) {
      const result = ev.results[i]
      if (result?.isFinal) continue
      const transcript = result?.[0]?.transcript ?? ''
      if (transcript) {
        interim = joinSpeechText(interim, transcript)
      }
    }
    speechInterimText = interim
    manualForm.text = joinSpeechText(joinSpeechText(speechBaseText, speechFinalText), interim)
    void runPrefilterPreview()
  }

  rec.onerror = (ev) => {
    if (speechRecognition !== rec) return
    const error = ev.error ?? ''
    if (error === 'no-speech' || error === 'aborted') {
      return
    }
    stopSpeechInput()
    if (error === 'not-allowed' || error === 'service-not-allowed') {
      ElMessage.error('浏览器未授予麦克风权限，请在地址栏允许麦克风后重试')
    } else {
      ElMessage.warning('语音识别暂时不可用，请重试或直接输入文本')
    }
  }

  rec.onend = () => {
    if (!listening.value || speechRecognition !== rec) return
    // 浏览器可能因静音自动结束当前会话；提交已确认文本后重启，保持连续听写
    speechBaseText = joinSpeechText(speechBaseText, speechFinalText)
    speechFinalText = ''
    speechInterimText = ''
    speechIgnoreBeforeIndex = 0
    speechResultCount = 0
    manualForm.text = speechBaseText
    scheduleSpeechRestart(rec, 250)
  }

  try {
    rec.start()
    listening.value = true
  } catch {
    speechRecognition = null
    listening.value = false
    ElMessage.warning('无法启动麦克风，请检查浏览器权限')
  }
}

/**
 * 用户手动编辑时只更新基准文本并记下当前结果序号，不停止识别。
 * 之后只接收新序号的结果，已删除内容不会被旧结果回填，听写也不会中断。
 */
function handleSpeechManualEdit() {
  if (!listening.value) return
  let nextBase = manualForm.text
  if (speechInterimText) {
    const index = nextBase.lastIndexOf(speechInterimText)
    if (index >= 0) {
      nextBase = nextBase.slice(0, index) + nextBase.slice(index + speechInterimText.length)
    }
  }
  speechBaseText = nextBase.trim()
  speechFinalText = ''
  speechInterimText = ''
  speechIgnoreBeforeIndex = speechResultCount
  manualForm.text = speechBaseText
}

function onSpeechTextInput() {
  void runPrefilterPreview()
  handleSpeechManualEdit()
}

function toggleSpeechInput() {
  if (!speechSupported) return
  if (listening.value) {
    stopSpeechInput()
  } else {
    startSpeechInput()
  }
}

async function submitManual() {
  if (manualForm.channel === 'OCR') {
    if (analyzingImages.value) {
      ElMessage.warning('图片正在识别中，请稍候再提交')
      return
    }
    if (uploadedImages.value.length === 0) {
      ElMessage.warning('请先选择或粘贴需要识别的聊天截图')
      return
    }
    if (mergedMissingFields.value.length > 0) {
      ElMessage.error(
        `截图合并识别信息不完整，缺少：${mergedMissingFields.value.join('、')}。请补充对应信息或上传包含完整聊天界面的截图后再提交`,
      )
      return
    }

    submittingManual.value = true
    lastBatchResult.value = null
    try {
      const fd = new FormData()
      const conversationName = mergedOcr.chatType === 'OTHER'
        ? mergedOcr.remark.trim()
        : mergedOcr.conversationName.trim()
      fd.append('channel', 'OCR')
      fd.append('text', mergedOcr.dialogueContent.trim())
      fd.append('chatType', mergedOcr.chatType)
      fd.append('conversationId', conversationName)
      fd.append('senderId', mergedOcr.sender.trim())
      fd.append(
        'ocrOverrides',
        JSON.stringify([
          {
            chatType: mergedOcr.chatType,
            conversationName,
            sender: mergedOcr.sender.trim(),
            dialogueContent: mergedOcr.dialogueContent.trim(),
          },
        ]),
      )
      for (const item of uploadedImages.value) {
        fd.append('files', item.file)
      }
      const result = await ingestManualMultipart(fd, crypto.randomUUID())
      lastResult.value = result
      showResultToast(result)
      await Promise.all([refreshOverview(), loadFragments(true)])
    } catch (error) {
      notifyError(error)
    } finally {
      submittingManual.value = false
    }
    return
  }

  if (!manualForm.text.trim()) {
    ElMessage.warning('请输入要采集的内容')
    return
  }

  submittingManual.value = true
  lastBatchResult.value = null
  try {
    const result = await ingestManualJson(
      {
        text: manualForm.text,
        channel: manualForm.channel,
        senderId: manualForm.senderId || undefined,
        conversationId: manualForm.conversationId || undefined,
      },
      crypto.randomUUID(),
    )
    lastResult.value = result
    showResultToast(result)
    await Promise.all([refreshOverview(), loadFragments(true)])
  } catch (error) {
    notifyError(error)
  } finally {
    submittingManual.value = false
  }
}

async function submitQq() {
  submittingQq.value = true
  lastBatchResult.value = null
  try {
    const result = await ingestQqOneBot({
      post_type: 'message',
      message_type: qqForm.messageType,
      group_id: qqForm.messageType === 'group' ? qqForm.groupId : undefined,
      user_id: qqForm.userId,
      message_id: qqForm.messageId || `qq-${Date.now()}`,
      raw_message: qqForm.rawMessage,
    })
    lastResult.value = result
    showResultToast(result)
    await Promise.all([refreshOverview(), loadFragments(true)])
  } catch (error) {
    notifyError(error)
    await refreshRetries()
  } finally {
    submittingQq.value = false
  }
}

async function submitWeChat() {
  submittingWechat.value = true
  lastBatchResult.value = null
  try {
    const result = await ingestWeChatILink({
      msgid: wechatForm.msgid || `wx-${Date.now()}`,
      from_user: wechatForm.fromUser,
      room_id: wechatForm.roomId,
      content: wechatForm.content,
      msg_type: 'text',
    })
    lastResult.value = result
    showResultToast(result)
    await Promise.all([refreshOverview(), loadFragments(true)])
  } catch (error) {
    notifyError(error)
    await refreshRetries()
  } finally {
    submittingWechat.value = false
  }
}

async function submitNotifyBatch() {
  submittingNotify.value = true
  lastResult.value = null
  try {
    const payload = notifyItems.value.map((item, idx) => ({
      ...item,
      notificationId: `web-sim-${Date.now()}-${idx}`,
    }))
    const batch = await ingestNotificationBatch(payload, crypto.randomUUID())
    lastBatchResult.value = batch
    ElMessage.success(
      `批量上报 ${batch.total} 条：进入抽取 ${batch.acceptedCount} 条，重复拦截 ${batch.dedupedCount} 条，闲聊过滤 ${batch.prefilterDroppedCount} 条`,
    )
    await Promise.all([refreshOverview(), loadFragments(true)])
  } catch (error) {
    notifyError(error)
  } finally {
    submittingNotify.value = false
  }
}

function addNotifyRow() {
  if (notifyItems.value.length >= 50) {
    ElMessage.warning('单批最多 50 条通知')
    return
  }
  notifyItems.value.push({
    appPackage: 'com.tencent.mm',
    appName: '微信',
    title: '通知',
    text: '',
    senderId: '',
  })
}

function removeNotifyRow(idx: number) {
  notifyItems.value.splice(idx, 1)
}

async function toggleBotOnline(source: SourceStatusView) {
  try {
    const updated = await updateIngestSourceStatus(source.sourceId, !source.online)
    ElMessage.success(`${updated.label} 通道已${updated.online ? '恢复上线' : '设为离线'}`)
    await refreshOverview()
  } catch (error) {
    notifyError(error)
  }
}

async function testUnsupportedSource() {
  try {
    await dispatchSource({ sourceType: 'TELEGRAM', text: '明天交电费' })
  } catch (error) {
    notifyError(error)
  }
}

function showResultToast(result: IngestResult) {
  if (result.deduped) {
    ElMessage.info('5 分钟内收到相同内容，已为您自动去重（未重复入库）')
  } else if (result.accepted) {
    ElMessage.success('已识别到待办特征，消息片段已入库并送往任务抽取')
  } else if (result.reason === 'GROUP_NOT_IN_WHITELIST' || result.reason === 'APP_NOT_IN_WHITELIST') {
    ElMessage.warning('该会话或应用不在当前授权白名单中，已跳过')
  } else {
    ElMessage.info('未发现待办关键词（如取件、缴费、时间约定等），仅留存片段记录')
  }
}

async function openAttachment(fragment: MessageFragment) {
  try {
    const blob = await fetchAttachmentBlob(fragment.id)
    if (previewUrl.value && !uploadedImages.value.some((i) => i.thumbUrl === previewUrl.value)) {
      URL.revokeObjectURL(previewUrl.value)
    }
    previewUrl.value = URL.createObjectURL(blob)
    previewIsImage.value = blob.type.startsWith('image/')
    previewTitle.value =
      (fragment.metadata?.attachmentFilename as string) || fragment.attachmentKey || '加密附件'
    previewVisible.value = true
  } catch (error) {
    notifyError(error)
  }
}

async function removeFragment(fragment: MessageFragment) {
  try {
    await ElMessageBox.confirm(
      '删除后将一并清除关联的加密附件，且不可恢复。',
      '删除这条采集片段？',
      { confirmButtonText: '删除', cancelButtonText: '取消', type: 'warning' },
    )
  } catch {
    return
  }
  try {
    await deleteFragment(fragment.id)
    ElMessage.success('已删除片段及关联附件')
    await Promise.all([refreshOverview(), loadFragments(true)])
  } catch (error) {
    notifyError(error)
  }
}

async function handleRetry(item: RetryItemView) {
  try {
    await retryIngest(item.id)
    ElMessage.success('重试成功，消息已重新进入采集管道')
    await Promise.all([refreshOverview(), loadFragments(true), refreshRetries()])
  } catch (error) {
    notifyError(error)
    await refreshRetries()
  }
}

async function loadExternalStatus() {
  checkingExternal.value = true
  try {
    externalStatus.value = await fetchExternalStatus()
  } catch {
    // 后端不可达时由全局拦截器统一提示，这里保留未知状态
    externalStatus.value = null
  } finally {
    checkingExternal.value = false
  }
}

async function refreshOverview() {
  try {
    const [srcList, st] = await Promise.all([listIngestSources(), fetchIngestStats()])
    sources.value = srcList
    stats.value = st
  } catch (error) {
    notifyError(error)
  }
}

async function refreshRetries() {
  try {
    retries.value = await listRetries()
  } catch {
    // 忽略
  }
}

async function loadFragments(reset = false) {
  if (reset) {
    fragments.value = []
    fragmentCursor.value = null
    loadingFragments.value = true
  } else {
    loadingMoreFragments.value = true
  }
  try {
    const page = await listFragments({
      sourceId: filterSource.value,
      prefiltered: filterPrefiltered.value,
      cursor: fragmentCursor.value ?? undefined,
      limit: 12,
    })
    fragments.value = reset ? page.items : [...fragments.value, ...page.items]
    fragmentCursor.value = page.nextCursor
  } catch (error) {
    notifyError(error)
  } finally {
    loadingFragments.value = false
    loadingMoreFragments.value = false
  }
}

function sourceLabel(code: SourceType) {
  return SOURCE_TYPE_META[code]?.label ?? code
}

function matchedKeywordsOf(f: MessageFragment): string[] {
  const raw = f.metadata?.matchedKeywords
  return Array.isArray(raw) ? (raw as string[]) : []
}

/**
 * “其它”类型把用户填写的备注存为会话标识，采集卡片顶部单独展示。
 * 兼容旧数据：历史 OCR 记录可能是 UNKNOWN 且会话标识就是备注文本。
 */
function fragmentRemark(f: MessageFragment): string {
  const isOcr = f.metadata?.channel === 'OCR' || Boolean(f.attachmentKey)
  if (!isOcr) return ''
  const chatType = f.metadata?.chatType
  if (chatType === 'GROUP' || chatType === 'PRIVATE') return ''
  const conversation = typeof f.conversationId === 'string' ? f.conversationId.trim() : ''
  if (!conversation || /^\[(群聊|私聊)\]/.test(conversation)) return ''
  return conversation
}

function formatFingerprintPreview(fp: string) {
  if (fp.length <= 24) return fp
  return `${fp.slice(0, 22)}…`
}

function toggleFingerprintExpand(id: string) {
  expandedFingerprints.value[id] = !expandedFingerprints.value[id]
}

onMounted(async () => {
  await Promise.all([
    refreshOverview(),
    loadFragments(true),
    refreshRetries(),
    loadExternalStatus(),
    listLexicon()
      .then((res) => {
        lexicon.value = res
      })
      .catch(() => {}),
  ])
})

onBeforeUnmount(() => {
  stopSpeechInput(false)
  for (const item of uploadedImages.value) {
    URL.revokeObjectURL(item.thumbUrl)
  }
})
</script>

<template>
  <section>
    <!-- 页头区 -->
    <header class="page-head">
      <div>
        <h1 class="page-head__title">信息采集</h1>
        <p class="page-head__sub">
          将零碎文本、聊天截图与通知收敛为标准片段，自动过滤闲聊并送入待办识别
        </p>
      </div>
      <div class="page-head__extra">
        <button type="button" class="btn-ghost" @click="howItWorksVisible = true">
          <svg
            width="15"
            height="15"
            viewBox="0 0 24 24"
            fill="none"
            stroke="currentColor"
            stroke-width="2"
            stroke-linecap="round"
            stroke-linejoin="round"
            aria-hidden="true"
          >
            <circle cx="12" cy="12" r="10" />
            <path d="M12 16v-4M12 8h.01" />
          </svg>
          <span>工作原理</span>
        </button>
      </div>
    </header>

    <!-- 核心数据概览条（KPI Strip） -->
    <div v-if="stats" class="kpi-strip">
      <div class="kpi-cell">
        <div class="kpi-cell__label">累计采集片段</div>
        <div class="kpi-cell__val">{{ stats.totalFragments }}</div>
        <div class="kpi-cell__sub">500 字内原文留痕</div>
      </div>
      <div class="kpi-cell">
        <div class="kpi-cell__label">进入待办识别</div>
        <div class="kpi-cell__val kpi-cell__val--brand">{{ stats.acceptedFragments }}</div>
        <div class="kpi-cell__sub">已投递事件总线</div>
      </div>
      <div class="kpi-cell">
        <div class="kpi-cell__label">自动过滤闲聊</div>
        <div class="kpi-cell__val">{{ stats.prefilterDroppedFragments }}</div>
        <div class="kpi-cell__sub">未命中待办特征</div>
      </div>
      <div class="kpi-cell">
        <div class="kpi-cell__label">加密托管附件</div>
        <div class="kpi-cell__val">{{ stats.encryptedAttachments }}</div>
        <div class="kpi-cell__sub">AES-GCM 加密留存</div>
      </div>
      <div class="kpi-cell">
        <div class="kpi-cell__label">失败待重试</div>
        <div
          class="kpi-cell__val"
          :class="stats.pendingRetries > 0 ? 'kpi-cell__val--warn' : 'kpi-cell__val--subtle'"
        >
          {{ stats.pendingRetries }}
        </div>
        <div class="kpi-cell__sub">回调退避队列</div>
      </div>
    </div>

    <!-- 快速投递（融合通道状态、计数、权限入口与投递表单） -->
    <div class="g-card">
      <div class="g-card__head">
        <h2 class="g-card__title">快速投递</h2>
        <div class="channel-tabs" role="tablist" aria-label="采集通道">
          <button
            v-for="cfg in CHANNEL_CONFIGS"
            :key="cfg.tab"
            type="button"
            role="tab"
            class="channel-tab"
            :class="{ 'is-active': activeTab === cfg.tab }"
            :aria-selected="activeTab === cfg.tab"
            @click="activeTab = cfg.tab"
          >
            <span>{{ cfg.label }}</span>
            <template v-if="statusForConfig(cfg).status === 'CONNECTED' || statusForConfig(cfg).status === 'ONLINE'">
              <span class="channel-tab__dot" aria-label="运行中" />
            </template>
            <template v-else-if="statusForConfig(cfg).status === 'READY'">
              <span class="channel-tab__dot" aria-label="已启用" />
              <span class="channel-tab__badge">已启用</span>
            </template>
            <template v-else-if="statusForConfig(cfg).status === 'DISABLED' || statusForConfig(cfg).status === 'OFFLINE'">
              <span class="channel-tab__dot channel-tab__dot--warn" />
              <span class="channel-tab__badge">已停用</span>
            </template>
            <template v-else>
              <span class="channel-tab__badge">需 {{ statusForConfig(cfg).requiredLevel }}</span>
            </template>
            <span class="channel-tab__count">{{ statusForConfig(cfg).fragmentCount }}</span>
          </button>
        </div>
      </div>

      <!-- 当前通道状态信息条 -->
      <div
        class="channel-banner"
        :class="{
          'channel-banner--muted': activeSourceStatus?.status === 'UNAUTHORIZED',
          'channel-banner--warn':
            activeSourceStatus?.status === 'DISABLED' || activeSourceStatus?.status === 'OFFLINE',
        }"
      >
        <div class="channel-banner__left">
          <span
            class="pill"
            :class="{
              'pill--brand':
                !activeSourceStatus ||
                activeSourceStatus.status === 'CONNECTED' ||
                activeSourceStatus.status === 'ONLINE' ||
                activeSourceStatus.status === 'READY',
              'pill--warn':
                activeSourceStatus?.status === 'DISABLED' || activeSourceStatus?.status === 'OFFLINE',
            }"
          >
            <span class="pill__dot" />
            {{
              activeSourceStatus?.status === 'DISABLED' || activeSourceStatus?.status === 'OFFLINE'
                ? '已停用'
                : activeSourceStatus?.status === 'UNAUTHORIZED'
                  ? `未开启 · 需 ${activeSourceStatus.requiredLevel}`
                  : activeSourceStatus?.status === 'READY'
                    ? '已启用'
                    : '运行中'
            }}
          </span>

          <span class="channel-banner__desc">
            {{ activeChannelConfig.desc }}
            <template v-if="activeSourceStatus && activeSourceStatus.whitelistCount !== null">
              · 白名单 {{ activeSourceStatus.whitelistCount > 0 ? `${activeSourceStatus.whitelistCount} 项` : '未限制' }}
            </template>
          </span>

          <el-popover placement="bottom-start" :width="360" trigger="hover">
            <template #reference>
              <button
                type="button"
                class="info-trigger"
                aria-label="查看接口与通道参数"
                title="查看接口与通道参数"
              >
                i
              </button>
            </template>
            <div class="tech-spec-box">
              <div style="font-size: 12px; font-weight: 600; color: var(--ink)">
                {{ activeChannelConfig.label }} · 接入参数
              </div>
              <div
                v-for="spec in activeChannelConfig.techSpecs"
                :key="spec.label"
                class="tech-spec-item"
              >
                <div>
                  <div style="font-size: 11px; color: var(--muted)">{{ spec.label }}</div>
                  <div class="tech-spec-item__code">{{ spec.value }}</div>
                </div>
                <el-button
                  v-if="spec.value.includes('/')"
                  link
                  type="primary"
                  size="small"
                  @click="copyToClipboard(spec.value, `已复制 ${spec.label}`)"
                >
                  复制
                </el-button>
              </div>
            </div>
          </el-popover>
        </div>

        <div class="channel-banner__right">
          <span>
            已采集 <strong class="mono" style="color: var(--ink)">{{ activeSourceStatus?.fragmentCount ?? 0 }}</strong> 条
            · 最低 {{ activeSourceStatus?.requiredLevel ?? activeChannelConfig.levelBadge }}
          </span>

          <el-button
            v-if="
              activeSourceStatus &&
              activeSourceStatus.authorized &&
              (activeSourceStatus.sourceId === 'QQ' || activeSourceStatus.sourceId === 'WECHAT')
            "
            size="small"
            plain
            @click="toggleBotOnline(activeSourceStatus)"
          >
            {{ activeSourceStatus.online ? '模拟离线' : '恢复上线' }}
          </el-button>

          <button
            v-else-if="activeSourceStatus && !activeSourceStatus.authorized"
            type="button"
            class="channel-banner__cta"
            @click="goToConsentTarget(activeSourceStatus.requiredLevel)"
          >
            前往开启 →
          </button>
        </div>
      </div>

      <!-- Tab 1: 手动投递 -->
      <div v-if="activeTab === 'manual'">
        <div
          v-if="manualServiceWarning"
          class="channel-banner channel-banner--warn"
          style="margin-bottom: 12px"
        >
          <div class="channel-banner__left">
            <span class="pill pill--warn">
              <span class="pill__dot" />
              推理服务异常
            </span>
            <span class="channel-banner__desc">{{ manualServiceWarning }}</span>
          </div>
          <div class="channel-banner__right">
            <el-button size="small" plain :loading="checkingExternal" @click="loadExternalStatus">
              重新检测
            </el-button>
          </div>
        </div>

        <div class="submode-bar">
          <div class="submode-pills" role="group" aria-label="手动采集方式">
            <button
              v-for="mode in MANUAL_CHANNELS"
              :key="mode.value"
              type="button"
              class="submode-pill"
              :class="{ 'is-active': manualForm.channel === mode.value }"
              @click="selectManualChannel(mode.value)"
            >
              {{ mode.label }}
            </button>
          </div>
          <span class="field-hint">
            <template v-if="manualForm.channel === 'TEXT'">输入或粘贴待办文本，系统自动脱敏并筛选待办线索</template>
            <template v-else-if="manualForm.channel === 'OCR'">上传或粘贴 1–5 张截图，自动识别合并文本并默认加密留存原图</template>
            <template v-else>支持上传录音自动转写（≤ {{ maxAudioMb }} MB）、浏览器听写或直接输入文本</template>
          </span>
        </div>

        <!-- TEXT -->
        <template v-if="manualForm.channel === 'TEXT'">
          <div class="preset-row">
            <button
              v-for="p in MANUAL_PRESETS"
              :key="p.label"
              type="button"
              class="preset-chip"
              @click="applyPreset(p)"
            >
              {{ p.label }}
            </button>
            <el-button size="small" link type="primary" @click="testUnsupportedSource">
              验证未支持来源（E1001）
            </el-button>
          </div>

          <div class="stack field-grid-2">
            <div>
              <label class="input-label">发送者</label>
              <el-input v-model="manualForm.senderId" placeholder="如：辅导员（手机号或证件号会自动脱敏）" />
            </div>
            <div>
              <label class="input-label">会话来源</label>
              <el-input v-model="manualForm.conversationId" placeholder="如：年级通知群 / 文件助手" />
            </div>
          </div>

          <div class="stack">
            <label class="input-label">消息正文</label>
            <el-input
              v-model="manualForm.text"
              type="textarea"
              :rows="3"
              placeholder="输入或粘贴需要识别的待办文本，超过 500 字自动截断"
              @input="runPrefilterPreview"
            />
          </div>
        </template>

        <!-- OCR -->
        <template v-else-if="manualForm.channel === 'OCR'">
          <div class="dropzone" tabindex="0" @paste="handleOcrPaste">
            <div class="dropzone__row">
              <div style="display: flex; flex-wrap: wrap; align-items: center; gap: 10px">
                <input
                  ref="fileInputRef"
                  type="file"
                  multiple
                  accept="image/*"
                  style="display: none"
                  @change="onFileChange"
                />
                <el-button
                  size="small"
                  :disabled="uploadedImages.length >= MAX_IMAGES || !externalReadyFor('ocr')"
                  @click="fileInputRef?.click()"
                >
                  选择聊天截图（{{ uploadedImages.length }} / {{ MAX_IMAGES }}）
                </el-button>
                <span>支持在此区域按 Ctrl+V 粘贴截图；单次最多 5 张、每张 ≤ {{ maxImageMb }} MB，默认加密留存原图</span>
                <el-button v-if="uploadedImages.length > 0" link type="danger" size="small" @click="clearAllImages">
                  清空图片
                </el-button>
              </div>
            </div>
          </div>

          <div v-if="uploadedImages.length > 0" class="ocr-thumbs">
            <div v-for="(item, idx) in uploadedImages" :key="item.id" class="ocr-thumb-item">
              <img
                :src="item.thumbUrl"
                :alt="item.file.name"
                class="ocr-thumb-item__img"
                title="点击查看大图"
                @click="previewLocalThumb(item)"
              />
              <div class="ocr-thumb-item__meta">
                <span>图 {{ idx + 1 }} · {{ (item.file.size / 1024).toFixed(0) }}K</span>
                <el-button link type="danger" size="small" style="padding: 0" @click="removeUploadedImage(item.id)">
                  删
                </el-button>
              </div>
            </div>
          </div>

          <div
            v-if="uploadedImages.length > 0"
            class="ocr-merged-card"
            :class="{ 'ocr-merged-card--incomplete': !analyzingImages && !isMergedOcrComplete }"
          >
            <div class="ocr-card__head">
              <div style="display: flex; align-items: center; gap: 8px; flex-wrap: wrap">
                <span class="ocr-card__name">
                  合并识别结果（共 {{ uploadedImages.length }} 张截图，归属为 1 次提交）
                </span>
                <span v-if="analyzingImages" class="pill">正在识别并合并图片内容…</span>
                <span v-else-if="isMergedOcrComplete" class="pill pill--brand">识别完整，可直接提交</span>
                <span v-else class="pill pill--warn">识别信息不完整</span>
              </div>
            </div>

            <div class="ocr-card__fields">
              <el-select
                v-model="mergedOcr.chatType"
                size="small"
                placeholder="会话类型"
                @change="onOcrChatTypeChange"
              >
                <el-option label="群聊" value="GROUP" />
                <el-option label="私聊" value="PRIVATE" />
                <el-option label="其它" value="OTHER" />
              </el-select>
              <el-input
                v-if="mergedOcr.chatType !== 'OTHER'"
                v-model="mergedOcr.conversationName"
                size="small"
                :placeholder="mergedOcr.chatType === 'PRIVATE' ? '私聊对象名称，如：私聊对象1' : '群聊名称，如：群聊1'"
              />
              <el-input
                v-else
                v-model="mergedOcr.remark"
                size="small"
                placeholder="备注，如：通知截图 / 课程表"
              />
              <el-input
                v-if="mergedOcr.chatType !== 'OTHER'"
                v-model="mergedOcr.sender"
                size="small"
                placeholder="发言者（默认用户）"
              />
            </div>

            <div style="margin-top: 8px">
              <el-input
                v-model="mergedOcr.dialogueContent"
                type="textarea"
                :rows="4"
                size="small"
                placeholder="群聊/私聊按左右侧标注对象与用户发言；修改上方名称会自动应用到全部消息"
                @input="runPrefilterPreview"
              />
            </div>

            <div v-if="!analyzingImages && mergedMissingFields.length > 0" class="ocr-card__missing">
              当前缺少：{{ mergedMissingFields.join('、') }}。请上传包含完整聊天界面的截图，或在上方补充对应字段。
            </div>
          </div>
        </template>

        <!-- VOICE -->
        <template v-else>
          <div class="preset-row">
            <input
              ref="audioInputRef"
              type="file"
              accept="audio/*,.mp3"
              style="display: none"
              @change="onAudioFileChange"
            />
            <el-button
              size="small"
              type="primary"
              plain
              :loading="transcribingAudio"
              :disabled="!externalReadyFor('asr')"
              @click="audioInputRef?.click()"
            >
              {{ transcribingAudio ? '正在识别录音…' : '上传录音（≤20MB）' }}
            </el-button>
            <el-button
              v-if="speechSupported"
              size="small"
              plain
              @click="toggleSpeechInput"
            >
              {{ listening ? '停止听写' : '麦克风实时听写' }}
            </el-button>
            <span class="field-hint">
              点击“麦克风实时听写”后持续收音，再次点击停止；也可上传 MP3 / WAV / M4A（单文件 ≤ {{ maxAudioMb }} MB）
            </span>
          </div>

          <div class="stack field-grid-2">
            <div>
              <label class="input-label">说话人</label>
              <el-input v-model="manualForm.senderId" placeholder="可选" />
            </div>
            <div>
              <label class="input-label">记录场景</label>
              <el-input v-model="manualForm.conversationId" placeholder="可选，如：语音速记" />
            </div>
          </div>

          <div class="stack">
            <label class="input-label">转写正文</label>
            <el-input
              v-model="manualForm.text"
              type="textarea"
              :rows="3"
              placeholder="语音转写后的文本内容将显示在此处，也可手动编辑补充"
              @input="onSpeechTextInput"
            />
          </div>
        </template>

        <div v-if="prefilterPreview" class="prefilter-hint">
          初筛实时预判：
          <strong :style="{ color: prefilterPreview.hit ? 'var(--pine)' : 'var(--muted)' }">
            {{ prefilterPreview.hit ? '命中待办特征，将送入抽取流程' : '未命中待办特征，将作为普通消息过滤' }}
          </strong>
          <template v-if="prefilterPreview.matchedKeywords.length">
            · 命中线索：{{ prefilterPreview.matchedKeywords.join('、') }}
          </template>
          <template v-if="prefilterPreview.suggestedType">
            · 归类：{{ prefilterPreview.suggestedType }}
          </template>
        </div>

        <div class="actions">
          <el-button
            type="primary"
            :loading="submittingManual || analyzingImages"
            @click="submitManual"
          >
            提交采集
          </el-button>
          <span class="field-hint">
            {{
              manualForm.channel === 'OCR'
                ? '同一次上传的全部截图将合并为一条内容提交；5 分钟内重复内容自动去重'
                : '同一发送者在 5 分钟内重复提交相似文本会自动去重，避免刷屏'
            }}
          </span>
        </div>
      </div>

      <!-- Tab 2: QQ 机器人 -->
      <div v-else-if="activeTab === 'qq'">
        <div class="stack field-grid-4">
          <div>
            <label class="input-label">会话类型</label>
            <el-select v-model="qqForm.messageType" style="width: 100%">
              <el-option label="群聊" value="group" />
              <el-option label="私聊" value="private" />
            </el-select>
          </div>
          <div>
            <label class="input-label">群号 (group_id)</label>
            <el-input v-model="qqForm.groupId" placeholder="群号" :disabled="qqForm.messageType !== 'group'" />
          </div>
          <div>
            <label class="input-label">发送者 QQ</label>
            <el-input v-model="qqForm.userId" placeholder="发送者 QQ" />
          </div>
          <div>
            <label class="input-label">消息 ID（可选）</label>
            <el-input v-model="qqForm.messageId" placeholder="留空自动生成" />
          </div>
        </div>
        <div class="stack">
          <label class="input-label">OneBot 消息内容</label>
          <el-input
            v-model="qqForm.rawMessage"
            type="textarea"
            :rows="3"
            placeholder="输入或粘贴 OneBot 消息文本，@ 等 CQ 码会自动剥离"
          />
        </div>
        <div class="actions">
          <el-button type="primary" :loading="submittingQq" @click="submitQq">模拟 QQ 机器人上报</el-button>
          <span class="field-hint">若在「权限控制」配置了群聊白名单，仅白名单内的群消息会被接收</span>
        </div>
      </div>

      <!-- Tab 3: 微信 iLink -->
      <div v-else-if="activeTab === 'wechat'">
        <div class="stack field-grid-3">
          <div>
            <label class="input-label">会话或群 (room_id)</label>
            <el-input v-model="wechatForm.roomId" placeholder="会话或群 room_id" />
          </div>
          <div>
            <label class="input-label">发送者 (from_user)</label>
            <el-input v-model="wechatForm.fromUser" placeholder="发送者 from_user" />
          </div>
          <div>
            <label class="input-label">msgid（可选）</label>
            <el-input v-model="wechatForm.msgid" placeholder="留空自动生成" />
          </div>
        </div>
        <div class="stack">
          <label class="input-label">微信消息正文</label>
          <el-input v-model="wechatForm.content" type="textarea" :rows="3" placeholder="输入模拟微信消息正文" />
        </div>
        <div class="actions">
          <el-button type="primary" :loading="submittingWechat" @click="submitWeChat">模拟微信 iLink 上报</el-button>
        </div>
      </div>

      <!-- Tab 4: 通知栏上报 -->
      <div v-else>
        <div style="margin-top: 12px">
          <div v-for="(item, idx) in notifyItems" :key="idx" class="notify-item-card">
            <el-input v-model="item.appPackage" placeholder="应用包名如 com.tencent.mm" size="small" />
            <el-input v-model="item.title" placeholder="通知标题" size="small" />
            <el-input v-model="item.text" placeholder="通知正文" size="small" />
            <button type="button" class="btn-text-danger" @click="removeNotifyRow(idx)">删除</button>
          </div>
        </div>
        <div class="actions">
          <el-button size="small" @click="addNotifyRow">+ 新增一条通知</el-button>
          <el-button type="primary" :loading="submittingNotify" @click="submitNotifyBatch">
            批量上报（{{ notifyItems.length }} 条）
          </el-button>
          <span class="field-hint">单批最多 50 条；非白名单应用的通知会被安全跳过</span>
        </div>
      </div>

      <!-- 最近一次投递回执 -->
      <div
        v-if="lastResult"
        class="result-banner"
        :class="{ 'result-banner--muted': !lastResult.accepted }"
      >
        <div>
          <strong>本次处理结果：</strong>
          <span v-if="lastResult.deduped">命中 5 分钟去重窗口，已静默跳过重复入库</span>
          <span v-else-if="lastResult.accepted">
            已入库并投递至抽取流
            <template v-if="lastResult.matchedKeywords?.length">
              （命中线索：{{ lastResult.matchedKeywords.join('、') }}）
            </template>
          </span>
          <span v-else-if="lastResult.reason === 'GROUP_NOT_IN_WHITELIST'">该群聊不在您的白名单内，已忽略</span>
          <span v-else-if="lastResult.reason === 'APP_NOT_IN_WHITELIST'">该应用不在您的白名单内，已忽略</span>
          <span v-else>未检测到明确待办特征，已仅留存片段记录</span>
        </div>
        <div class="field-hint" style="margin-top: 4px">
          来源：{{ sourceLabel(lastResult.sourceId) }}
          · 片段编号：<span class="mono">{{ lastResult.messageId ?? '—' }}</span>
          <span v-if="lastResult.fingerprint">
            · 指纹：<span class="mono">{{ formatFingerprintPreview(lastResult.fingerprint) }}</span>
          </span>
          <span v-if="lastResult.attachmentKey"> · 已加密保存附件</span>
        </div>
      </div>

      <!-- 最近一次通知批量回执 -->
      <div v-if="lastBatchResult" class="result-banner">
        <strong>批量上报结果（共 {{ lastBatchResult.total }} 条）：</strong>
        进入抽取 {{ lastBatchResult.acceptedCount }} 条 · 重复拦截 {{ lastBatchResult.dedupedCount }} 条 ·
        闲聊过滤 {{ lastBatchResult.prefilterDroppedCount }} 条 · 非白名单忽略 {{ lastBatchResult.scopeFilteredCount }} 条
      </div>
    </div>

    <!-- 已采集消息片段 -->
    <div class="g-card">
      <div class="g-card__head">
        <div class="g-card__title-group">
          <h2 class="g-card__title">已采集消息片段</h2>
          <span class="pill pill--mono">{{ stats?.totalFragments ?? fragments.length }}</span>
        </div>

        <div style="display: flex; flex-wrap: wrap; gap: 8px">
          <el-select v-model="filterSource" size="small" style="width: 120px" @change="loadFragments(true)">
            <el-option label="全部来源" value="" />
            <el-option label="手动" value="MANUAL" />
            <el-option label="QQ" value="QQ" />
            <el-option label="QQ 官方" value="QQ_OFFICIAL" />
            <el-option label="微信" value="WECHAT" />
            <el-option label="通知" value="NOTIFY" />
          </el-select>
          <el-select v-model="filterPrefiltered" size="small" style="width: 148px" @change="loadFragments(true)">
            <el-option label="全部状态" value="" />
            <el-option label="已进入待办流" :value="true" />
            <el-option label="已过滤（非待办）" :value="false" />
          </el-select>
        </div>
      </div>

      <el-empty
        v-if="!loadingFragments && fragments.length === 0"
        description="暂无采集记录，可在上方选择示例消息或上传截图立即体验"
      />

      <ul v-else class="fragment-list">
        <li
          v-for="item in fragments"
          :key="item.id"
          class="fragment-item"
          :class="{ 'fragment-item--filtered': !item.prefiltered }"
        >
          <div class="fragment-item__top">
            <div class="fragment-item__badges">
              <span class="pill">{{ sourceLabel(item.sourceId) }}</span>
              <span class="pill" :class="item.prefiltered ? 'pill--brand' : ''">
                {{ item.prefiltered ? '已进入待办流' : '已过滤' }}
              </span>
              <span v-if="item.truncated" class="pill pill--warn">超 500 字已截断</span>
              <span
                v-if="fragmentRemark(item)"
                class="pill fragment-item__remark"
                :title="fragmentRemark(item)"
              >
                备注 · {{ fragmentRemark(item) }}
              </span>
              <span v-for="kw in matchedKeywordsOf(item)" :key="kw" class="keyword-tag">
                {{ kw }}
              </span>
            </div>

            <div class="fragment-item__actions">
              <button
                v-if="item.attachmentKey && !isImageFragment(item)"
                type="button"
                class="btn-text-brand"
                @click="openAttachment(item)"
              >
                查看解密附件
              </button>
              <button type="button" class="btn-text-danger" @click="removeFragment(item)">
                删除
              </button>
            </div>
          </div>

          <div class="fragment-item__text">{{ item.text }}</div>

          <FragmentGallery v-if="isImageFragment(item)" :fragment="item" />

          <div class="fragment-item__foot">
            <div class="fragment-item__meta">
              <span class="mono">{{ formatDateTime(item.capturedAt) }}</span>
              <span v-if="item.senderId">发送者 {{ item.senderId }}</span>
            </div>

            <div style="display: flex; align-items: center; gap: 6px; flex-wrap: wrap">
              <button
                type="button"
                class="fp-chip"
                :title="expandedFingerprints[item.id] ? '点击收起指纹' : '点击展开完整指纹'"
                @click="toggleFingerprintExpand(item.id)"
              >
                <span>
                  {{ expandedFingerprints[item.id] ? item.fingerprint : formatFingerprintPreview(item.fingerprint) }}
                </span>
              </button>
              <button
                type="button"
                class="fp-chip"
                title="复制去重指纹"
                aria-label="复制去重指纹"
                @click="copyToClipboard(item.fingerprint, '已复制去重指纹')"
              >
                <svg
                  width="12"
                  height="12"
                  viewBox="0 0 24 24"
                  fill="none"
                  stroke="currentColor"
                  stroke-width="2"
                  stroke-linecap="round"
                  stroke-linejoin="round"
                  aria-hidden="true"
                >
                  <rect x="9" y="9" width="13" height="13" rx="2" />
                  <path d="M5 15H4a2 2 0 0 1-2-2V4a2 2 0 0 1 2-2h9a2 2 0 0 1 2 2v1" />
                </svg>
                <span>复制</span>
              </button>
            </div>
          </div>
        </li>
      </ul>

      <div v-if="fragmentCursor" class="actions">
        <el-button :loading="loadingMoreFragments" @click="loadFragments(false)">加载更多</el-button>
      </div>
    </div>

    <!-- 失败退避队列与校园初筛词典 -->
    <div class="g-card">
      <el-collapse>
        <el-collapse-item name="lexicon">
          <template #title>
            <div style="display: flex; align-items: center; gap: 10px">
              <span style="font-weight: 600; color: var(--ink)">校园初筛词典与异常重试队列</span>
              <span v-if="retries.length > 0" class="pill pill--warn">
                {{ retries.length }} 条待处理
              </span>
            </div>
          </template>

          <div v-if="retries.length > 0" style="margin-bottom: 18px">
            <div class="g-card__title" style="font-size: 14px; margin-bottom: 10px">
              回调失败重试队列（最多 5 次退避）
            </div>
            <el-table :data="retries" size="small">
              <el-table-column prop="sourceId" label="来源" width="90" />
              <el-table-column prop="errorCode" label="错误码" width="90">
                <template #default="{ row }">
                  <span class="mono">{{ row.errorCode ?? '—' }}</span>
                </template>
              </el-table-column>
              <el-table-column prop="errorMessage" label="原因" />
              <el-table-column label="进度" width="90">
                <template #default="{ row }">{{ row.retryCount }} / {{ row.maxRetries }}</template>
              </el-table-column>
              <el-table-column prop="status" label="状态" width="100" />
              <el-table-column label="操作" width="90">
                <template #default="{ row }">
                  <el-button
                    v-if="row.status === 'PENDING'"
                    link
                    type="primary"
                    size="small"
                    @click="handleRetry(row)"
                  >
                    立即重试
                  </el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>

          <div class="g-card__title" style="font-size: 14px; margin-bottom: 10px">
            预置校园与职场待办词典（共 {{ lexicon.length }} 组词条）
          </div>
          <div v-for="(items, type) in lexiconGroups" :key="type" style="margin-bottom: 10px">
            <strong style="margin-right: 8px; color: var(--ink-soft)">{{ type }}：</strong>
            <span v-for="entry in items" :key="entry.id" class="keyword-tag" style="margin: 2px 4px 2px 0">
              {{ entry.word }}
              <template v-if="entry.synonyms?.length">（{{ entry.synonyms.slice(0, 3).join('/') }}）</template>
            </span>
          </div>
        </el-collapse-item>
      </el-collapse>
    </div>

    <!-- 工作原理弹窗 -->
    <el-dialog v-model="howItWorksVisible" title="信息采集工作原理" width="540px">
      <div class="how-steps">
        <div class="how-step">
          <div class="how-step__num">01</div>
          <div>
            <div class="how-step__title">授权与白名单校验</div>
            <div class="how-step__desc">
              当前授权为 <strong>{{ currentLevelSummary }}</strong>。仅允许当前权限覆盖的通道进入，并在白名单与免打扰规则内安全放行。
            </div>
          </div>
        </div>
        <div class="how-step">
          <div class="how-step__num">02</div>
          <div>
            <div class="how-step__title">截图 OCR / 文本脱敏与去重</div>
            <div class="how-step__desc">
              多张截图合并提取对话内容与发送者；自动对手机号、证件号脱敏并截断超长文本，5 分钟窗口内基于内容指纹自动去重。
            </div>
          </div>
        </div>
        <div class="how-step">
          <div class="how-step__num">03</div>
          <div>
            <div class="how-step__title">校园词典 / 正则初筛</div>
            <div class="how-step__desc">
              通过预置校园待办词典（Trie 前缀树）与时间动作正则识别取件、缴费、预约等有效线索，日常闲聊将被安全过滤。
            </div>
          </div>
        </div>
        <div class="how-step">
          <div class="how-step__num">04</div>
          <div>
            <div class="how-step__title">进入待办抽取流</div>
            <div class="how-step__desc">
              命中待办特征的消息片段会入库留痕并投递至事件总线，进入后续结构化任务抽取与提醒流程。
            </div>
          </div>
        </div>
      </div>
      <template #footer>
        <el-button @click="goToConsentTarget(auth.level ?? 'L1'); howItWorksVisible = false">
          管理权限与白名单
        </el-button>
        <el-button type="primary" @click="howItWorksVisible = false">知道了</el-button>
      </template>
    </el-dialog>

    <!-- 加密附件预览弹窗 -->
    <el-dialog v-model="previewVisible" :title="previewTitle" width="520px">
      <img
        v-if="previewIsImage && previewUrl"
        :src="previewUrl"
        alt="附件预览"
        style="max-width: 100%; border-radius: 8px"
      />
      <div v-else-if="previewUrl">
        <p class="field-hint" style="margin-bottom: 12px">已使用当前用户密钥完成 AES-GCM 解密。</p>
        <a :href="previewUrl" :download="previewTitle" style="color: var(--pine); text-decoration: underline">
          下载附件
        </a>
      </div>
    </el-dialog>
  </section>
</template>
