<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  analyzeScreenshots,
  deleteFragment,
  fetchAttachmentBlob,
  fetchExternalStatus,
  fetchIngestStats,
  fetchQqOfficialLogin,
  ingestManualJson,
  ingestManualMultipart,
  ingestNotificationBatch,
  ingestWeChatILink,
  listFragments,
  listIngestSources,
  listLexicon,
  listRetries,
  loginQqOfficial,
  logoutQqOfficial,
  previewAiExtraction,
  previewPrefilter,
  reconnectQqOfficial,
  retryIngest,
  transcribeAudio,
  updateIngestSourceStatus,
} from '@/api/ingest'
import { notifyError } from '@/api/http'
import { fetchLlmConfig } from '@/api/llm'
import FragmentGallery from '@/components/FragmentGallery.vue'
import { CONSENT_LEVEL_LABELS, SOURCE_TYPE_META } from '@/constants/enums'
import { useAuthStore } from '@/stores/auth'
import { useClientConfigStore } from '@/stores/clientConfig'
import { copyToClipboard, formatDateTime } from '@/utils/format'
import { TASK_TYPE_OPTIONS } from '@/utils/inboxLabels'
import { isImageFragment } from '@/utils/attachments'
import type {
  AiPreviewOverride,
  AiPreviewResult,
  BatchIngestResult,
  ConsentLevel,
  ExternalStatusView,
  IngestResult,
  IngestStatsView,
  LexiconItemView,
  ManualIngestResult,
  MessageFragment,
  PrefilterPreviewResult,
  QqOfficialLoginView,
  RetryItemView,
  ScreenshotBatchOcrResponse,
  ScreenshotChatTurn,
  SourceStatusView,
  SourceType,
} from '@/types/api'

const MAX_IMAGES = 5
/** 已采集片段的每页条数；10 秒自动刷新只覆盖首屏，避免打断「加载更多」 */
const FRAGMENT_PAGE_SIZE = 12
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
  /** 暂未开放的通道：置灰、不可点击 */
  disabled?: boolean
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
    sourceId: 'QQ_OFFICIAL',
    label: 'QQBot',
    levelBadge: 'L2',
    fallbackRequired: 'L2',
    desc: '群@消息与单聊消息将自动进入采集',
    techSpecs: [
      { label: '登录接口', value: 'POST /api/v1/ingest/qq-official/login' },
      { label: '事件入口', value: 'POST /api/v1/ingest/bot/qq-official' },
    ],
  },
  {
    tab: 'wechat',
    sourceId: 'WECHAT',
    label: '微信 iLink',
    levelBadge: 'L2',
    fallbackRequired: 'L2',
    desc: '暂未开放：等 iLink 回调联调通过后再上线',
    techSpecs: [{ label: 'HTTP 回调', value: 'POST /api/v1/ingest/bot/wechat' }],
    disabled: true,
  },
  {
    tab: 'notify',
    sourceId: 'NOTIFY',
    label: '通知栏上报',
    levelBadge: 'L3',
    fallbackRequired: 'L3',
    desc: '暂未开放：需要端侧（手机/桌面）通知监听程序接入后才会上报',
    techSpecs: [{ label: '批量接口', value: 'POST /api/v1/ingest/notification' }],
    disabled: true,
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

/** 文本粘贴只展示一条示例，刷新按钮轮换到下一条 */
const presetIndex = ref(0)
const currentPreset = computed(() => MANUAL_PRESETS[presetIndex.value] ?? MANUAL_PRESETS[0])

function refreshPreset() {
  presetIndex.value = (presetIndex.value + 1) % MANUAL_PRESETS.length
}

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
/** 默认只展示进入待办流的片段，规则未命中的片段默认隐藏 */
const filterPrefiltered = ref<boolean | ''>(true)
const expandedFingerprints = ref<Record<string, boolean>>({})

const lastResult = ref<ManualIngestResult | IngestResult | null>(null)
const lastBatchResult = ref<BatchIngestResult | null>(null)
const prefilterPreview = ref<PrefilterPreviewResult | null>(null)

/** AI 处理：大模型启用时按钮先走同步预览，确认后再提交采集 */
const aiAvailable = ref(false)
const aiProcessing = ref(false)
const aiProcessed = ref(false)
const aiPreview = ref<AiPreviewResult | null>(null)
let aiPreviewSeq = 0
const AI_TIME_PRECISIONS = [
  { code: 'MINUTE', name: '分钟' },
  { code: 'HOUR', name: '小时' },
  { code: 'DAY', name: '天' },
  { code: 'RANGE', name: '区间' },
  { code: 'UNKNOWN', name: '待定' },
] as const
/** AI 预览结果的可编辑副本；提交时作为 aiPreviewOverride 覆盖后台结果 */
const aiEdit = reactive({
  title: '',
  type: '',
  windowStart: null as Date | null,
  windowEnd: null as Date | null,
  deadline: null as Date | null,
  timePrecision: 'UNKNOWN',
  place: '',
})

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
/** “提交信息”按钮自己的 loading，避免和 AI 按钮同时转圈 */
const submittingDirect = ref(false)
const speechSupported =
  typeof window !== 'undefined' &&
  ('SpeechRecognition' in window || 'webkitSpeechRecognition' in window)
const listening = ref(false)
/** 语音：ASR 出结果后才展示说话人/场景/正文，与截图识别的合并卡片同思路 */
const voiceReady = ref(false)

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

// QQBot 登录（QQ 开放平台官方机器人）
const QQ_OPEN_PLATFORM_URL = 'https://q.qq.com/'
const qqLogin = ref<QqOfficialLoginView | null>(null)
const qqLoginForm = reactive({ appId: '', appSecret: '', bindPhone: '' })
const qqLoggingIn = ref(false)
const qqReconnecting = ref(false)
let qqLoginPollTimer: ReturnType<typeof setInterval> | null = null

const qqConnected = computed(() => qqLogin.value?.state === 'ONLINE')

/** 有页面凭据，或由环境变量凭据连上时，展示只读的凭据概览而不是空白表单 */
const qqHasCredential = computed(
  () => Boolean(qqLogin.value?.loggedIn) || qqLogin.value?.mode === 'ENV',
)

/** 顶部通道横幅的状态文案：QQBot 只看真实连接状态 */
const bannerPillText = computed(() => {
  if (activeTab.value === 'qq') {
    return qqConnected.value ? '已连接' : '未连接'
  }
  const s = activeSourceStatus.value
  if (!s) return '运行中'
  if (s.status === 'DISABLED' || s.status === 'OFFLINE') return '已停用'
  if (s.status === 'UNAUTHORIZED') return `未开启 · 需 ${s.requiredLevel}`
  if (s.status === 'READY') return '已启用'
  return '运行中'
})

const bannerPillClass = computed(() => {
  if (activeTab.value === 'qq') {
    return qqConnected.value ? { 'pill--brand': true } : { 'pill--warn': true }
  }
  const s = activeSourceStatus.value
  return {
    'pill--brand': !s || s.status === 'CONNECTED' || s.status === 'ONLINE' || s.status === 'READY',
    'pill--warn': s?.status === 'DISABLED' || s?.status === 'OFFLINE',
  }
})

function stopQqLoginPoll() {
  if (qqLoginPollTimer) {
    clearInterval(qqLoginPollTimer)
    qqLoginPollTimer = null
  }
}

/** 连接中每 3 秒刷新一次状态，直到 ONLINE / FAILED / DISCONNECTED */
function ensureQqLoginPoll() {
  stopQqLoginPoll()
  if (qqLogin.value?.state !== 'CONNECTING') return
  qqLoginPollTimer = setInterval(async () => {
    try {
      qqLogin.value = await fetchQqOfficialLogin()
    } catch {
      // 轮询失败不打扰用户，下一次继续
    }
    if (qqLogin.value?.state !== 'CONNECTING') {
      stopQqLoginPoll()
      await refreshOverview()
    }
  }, 3000)
}

async function loadQqLogin() {
  try {
    qqLogin.value = await fetchQqOfficialLogin()
    ensureQqLoginPoll()
  } catch {
    // 未登录或接口不可用时保持默认未登录态
  }
}

async function submitQqLogin() {
  const appId = qqLoginForm.appId.trim()
  const appSecret = qqLoginForm.appSecret.trim()
  if (!/^\d{5,32}$/.test(appId)) {
    ElMessage.warning('AppID 应为 5–32 位数字（QQ 开放平台机器人 AppID）')
    return
  }
  if (appSecret.length < 8) {
    ElMessage.warning('AppSecret 长度不足 8 位，请检查是否复制完整')
    return
  }
  qqLoggingIn.value = true
  try {
    qqLogin.value = await loginQqOfficial({
      appId,
      appSecret,
      bindPhone: qqLoginForm.bindPhone.trim() || undefined,
    })
    qqLoginForm.appSecret = ''
    ElMessage.success('已保存登录凭据，正在连接 QQ 官方 Gateway')
    ensureQqLoginPoll()
    await refreshOverview()
  } catch (error) {
    notifyError(error)
  } finally {
    qqLoggingIn.value = false
  }
}

/** 手动重连：沿用已保存的凭据（页面登录或环境变量），只重置 Gateway 连接 */
async function reconnectQqBot() {
  qqReconnecting.value = true
  try {
    qqLogin.value = await reconnectQqOfficial()
    ElMessage.success('已发起重连，正在连接 QQ 官方 Gateway')
    ensureQqLoginPoll()
  } catch (error) {
    notifyError(error)
  } finally {
    qqReconnecting.value = false
  }
}

async function qqLogout() {  try {
    await ElMessageBox.confirm(
      '退出登录会删除服务端保存的 AppID / AppSecret 并断开 Gateway，机器人将不再接收消息。',
      '退出 QQBot 登录',
      { type: 'warning', confirmButtonText: '退出登录', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  try {
    qqLogin.value = await logoutQqOfficial()
    qqLoginForm.appSecret = ''
    stopQqLoginPoll()
    ElMessage.success('已退出 QQBot 登录')
    await refreshOverview()
  } catch (error) {
    notifyError(error)
  }
}

// 切到 QQBot 页签时刷新一次真实连接状态（其它页签不轮询）
watch(activeTab, (tab) => {
  if (tab === 'qq') void loadQqLogin()
})

/** 只读信息框：点一下全选，方便复制 AppID */
function selectInputText(event: FocusEvent) {
  const target = event.target as HTMLInputElement | null
  target?.select()
}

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

/** 通知栏上报需要 L3（通知感知）；未授权时禁用提交并引导开启 */
const notifyAuthorized = computed(() => sourceMap.value.NOTIFY?.authorized === true)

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

const aiButtonLabel = computed(() => {
  if (aiProcessing.value) return 'AI处理中…'
  return aiProcessed.value ? '提交采集' : 'AI处理'
})

const manualActionHint = computed(() => {
  if (aiAvailable.value) {
    return aiProcessed.value
      ? 'AI 已处理，确认内容无误后提交采集'
      : '先由大模型提取时间、地点与任务，处理完成后再提交采集'
  }
  return manualForm.channel === 'OCR'
    ? '同一次上传的全部截图将合并为一条内容提交；5 分钟内重复内容自动去重'
    : '同一发送者在 5 分钟内重复提交相似文本会自动去重，避免刷屏'
})

function asDate(value: string | null): Date | null {
  if (!value) return null
  const date = new Date(value)
  return Number.isNaN(date.getTime()) ? null : date
}

function applyAiPreview(result: AiPreviewResult) {
  aiPreview.value = result
  aiEdit.title = result.title ?? ''
  aiEdit.type = result.type ?? ''
  aiEdit.windowStart = asDate(result.windowStart)
  aiEdit.windowEnd = asDate(result.windowEnd)
  aiEdit.deadline = asDate(result.deadline)
  aiEdit.timePrecision = result.timePrecision || 'UNKNOWN'
  aiEdit.place = result.place ?? ''
}

function aiOverridePayload(): AiPreviewOverride | undefined {
  if (!aiProcessed.value || !aiPreview.value) return undefined
  return {
    title: aiEdit.title.trim() || null,
    type: aiEdit.type || null,
    windowStart: aiEdit.windowStart ? aiEdit.windowStart.toISOString() : null,
    windowEnd: aiEdit.windowEnd ? aiEdit.windowEnd.toISOString() : null,
    deadline: aiEdit.deadline ? aiEdit.deadline.toISOString() : null,
    timePrecision: aiEdit.timePrecision || 'UNKNOWN',
    place: aiEdit.place.trim() || null,
  }
}

function onAiTimeChange() {
  if (aiEdit.deadline) {
    aiEdit.timePrecision = 'MINUTE'
  } else if (aiEdit.windowStart && aiEdit.windowEnd) {
    aiEdit.timePrecision = 'RANGE'
  }
}

/** 模型确实被调用并给出了结论（即使结论是“没有待办”），不能算“AI 未生效” */
const aiModelAnalyzed = computed(
  () => Boolean(aiPreview.value?.modelUsed || aiPreview.value?.modelError === 'EMPTY_RESULT'),
)
const aiEmptyResult = computed(() => aiPreview.value?.modelError === 'EMPTY_RESULT')

const aiErrorText = computed(() => {
  const error = aiPreview.value?.modelError
  if (!error) return '模型未返回有效结果'
  if (error === 'TIMEOUT') return '请求超时，请检查网络或调大服务端 glean.task.extract.timeout-ms'
  if (error === 'NETWORK_ERROR') return '无法连接模型服务，请检查 Base URL / 网络 / 代理'
  if (error.startsWith('RESPONSE_PARSE_FAILED')) {
    return `模型返回内容无法解析（${error}），请确认模型支持 JSON 输出`
  }
  if (error === 'INVALID_JSON') return '模型返回不是合法 JSON，请重试或换用支持 JSON 输出的模型'
  if (error === 'OUTPUT_TRUNCATED') {
    return '模型输出被截断，请在「大模型管理」把最大输出 Token 调到 2048 以上'
  }
  if (error === 'EMPTY_RESULT') return '模型没有抽取到可用字段，可换模型或补充提示词'
  if (error === 'NOT_CONFIGURED') return '大模型配置未生效，请重新保存配置'
  if (error.startsWith('HTTP_401') || error.startsWith('HTTP_403')) {
    return '鉴权失败，请检查 API Key'
  }
  if (error === 'HTTP_404') return '接口地址不存在，请检查 Base URL 是否包含 /v1'
  if (error === 'HTTP_400' || error === 'HTTP_422') {
    return '请求参数或模型名不被供应商接受'
  }
  return error
})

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

function selectChannelTab(cfg: ChannelConfig) {
  if (cfg.disabled) return
  activeTab.value = cfg.tab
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
  voiceReady.value = false
  try {
    const fd = new FormData()
    fd.append('file', file)
    const res = await transcribeAudio(fd)
    if (!res.text?.trim()) {
      ElMessage.warning('未从录音中识别到有效语音内容，请尝试更清晰的音频或手动输入')
      return
    }
    manualForm.text = res.text.trim()
    voiceReady.value = true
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

async function loadAiAvailability() {
  try {
    const config = await fetchLlmConfig()
    aiAvailable.value = Boolean(config.enabled && config.baseUrl && config.model)
  } catch {
    // 配置接口失败时按未启用处理，退回普通提交
    aiAvailable.value = false
  }
}

function resetAiState() {
  aiPreviewSeq += 1
  aiProcessing.value = false
  aiProcessed.value = false
  aiPreview.value = null
  aiEdit.title = ''
  aiEdit.type = ''
  aiEdit.windowStart = null
  aiEdit.windowEnd = null
  aiEdit.deadline = null
  aiEdit.timePrecision = 'UNKNOWN'
  aiEdit.place = ''
}

function manualTextForAction(): string {
  return manualForm.channel === 'OCR'
    ? mergedOcr.dialogueContent.trim()
    : manualForm.text.trim()
}

function validateManualForAction(): boolean {
  if (manualForm.channel === 'OCR') {
    if (analyzingImages.value) {
      ElMessage.warning('图片正在识别中，请稍候再处理')
      return false
    }
    if (uploadedImages.value.length === 0) {
      ElMessage.warning('请先选择或粘贴需要识别的聊天截图')
      return false
    }
    if (mergedMissingFields.value.length > 0) {
      ElMessage.error(
        `截图合并识别信息不完整，缺少：${mergedMissingFields.value.join('、')}。请补充对应信息或上传包含完整聊天界面的截图后再处理`,
      )
      return false
    }
  }
  if (!manualTextForAction()) {
    ElMessage.warning('请输入要采集的内容')
    return false
  }
  return true
}

async function processWithAi() {
  if (aiProcessing.value || !validateManualForAction()) return
  const seq = ++aiPreviewSeq
  aiProcessing.value = true
  aiPreview.value = null
  try {
    const result = await previewAiExtraction({
      text: manualTextForAction(),
      capturedAt: new Date().toISOString(),
    })
    if (seq !== aiPreviewSeq) return
    applyAiPreview(result)
    aiProcessed.value = true
    if (result.title && result.title.trim()) {
      ElMessage.success(`AI 处理完成：${result.title}`)
    } else {
      ElMessage.warning('AI 处理完成，但没有识别出明确任务；仍可提交由后台继续判断')
    }
  } catch (error) {
    if (seq === aiPreviewSeq) {
      aiProcessed.value = false
      aiPreview.value = null
    }
    notifyError(error)
  } finally {
    if (seq === aiPreviewSeq) {
      aiProcessing.value = false
    }
  }
}

async function onManualPrimaryAction() {
  if (aiAvailable.value && !aiProcessed.value) {
    await processWithAi()
    return
  }
  await submitManual({ useAiPreview: true })
}

/** 跳过 AI 预览，直接提交原始文本/截图识别结果 */
async function submitDirect() {
  if (submittingManual.value || analyzingImages.value || aiProcessing.value) return
  submittingDirect.value = true
  try {
    await submitManual({ useAiPreview: false })
  } finally {
    submittingDirect.value = false
  }
}

async function runPrefilterPreview() {
  // 文本/通道变化后，之前的 AI 处理结果失效
  resetAiState()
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
 * 有发言人名称时输出“昵称：正文”，方便核对谁说了什么；
 * “我”是右侧气泡的兜底标识，不写进正文。
 */
function rebuildOcrDialogue() {
  if (mergedOcr.messages.length === 0) {
    mergedOcr.dialogueContent = mergedOcr.fallbackText
    return
  }
  const lines: string[] = []
  for (const turn of mergedOcr.messages) {
    const content = turn.content.trim()
    if (!content) continue
    const speaker = turn.speaker?.trim() ?? ''
    lines.push(speaker && speaker !== '我' ? `${speaker}：${content}` : content)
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
    if (manualForm.text.trim()) {
      voiceReady.value = true
    }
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
    if (speechFinalText) {
      // 拿到已确认的识别结果，才展示说话人/场景/正文
      voiceReady.value = true
    }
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
  // 正文被清空时回到初始态：隐藏说话人 / 场景 / 正文，等待下一次录音或听写
  if (!manualForm.text.trim()) {
    voiceReady.value = false
  }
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

async function submitManual(options: { useAiPreview?: boolean } = {}) {
  const useAiPreview = options.useAiPreview !== false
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
      if (useAiPreview && aiProcessed.value && aiPreview.value?.previewId) {
        fd.append('aiPreviewId', aiPreview.value.previewId)
      }
      const override = useAiPreview ? aiOverridePayload() : undefined
      if (override) {
        fd.append('aiPreviewOverride', JSON.stringify(override))
      }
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
      resetAiState()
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
        aiPreviewId: useAiPreview && aiProcessed.value
          ? aiPreview.value?.previewId ?? undefined
          : undefined,
        aiPreviewOverride: useAiPreview ? aiOverridePayload() : undefined,
      },
      crypto.randomUUID(),
    )
    lastResult.value = result
    showResultToast(result)
    await Promise.all([refreshOverview(), loadFragments(true)])
    resetAiState()
  } catch (error) {
    notifyError(error)
  } finally {
    submittingManual.value = false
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
  if (!notifyAuthorized.value) {
    ElMessage.warning('通知栏上报需要 L3 通知感知授权，请先在「权限控制」中开启')
    return
  }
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
      `批量上报 ${batch.total} 条：进入抽取 ${batch.acceptedCount} 条，重复拦截 ${batch.dedupedCount} 条，规则未命中 ${batch.prefilterDroppedCount} 条`,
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

/**
 * 加载片段列表。
 *
 * @param reset  回到首屏（清空已加载的分页）
 * @param silent 后台刷新：不闪空列表、不弹错误提示，供 10 秒轮询与手动刷新复用
 */
async function loadFragments(reset = false, silent = false) {
  if (reset) {
    if (!silent) {
      fragments.value = []
      fragmentCursor.value = null
      loadingFragments.value = true
    }
  } else {
    loadingMoreFragments.value = true
  }
  try {
    const page = await listFragments({
      sourceId: filterSource.value,
      prefiltered: filterPrefiltered.value,
      cursor: fragmentCursor.value ?? undefined,
      limit: FRAGMENT_PAGE_SIZE,
    })
    fragments.value = reset ? page.items : [...fragments.value, ...page.items]
    fragmentCursor.value = page.nextCursor
  } catch (error) {
    // 后台轮询失败不打扰用户，下一次继续
    if (!silent) notifyError(error)
  } finally {
    loadingFragments.value = false
    loadingMoreFragments.value = false
  }
}

/** 手动刷新：片段列表 + 顶部统计（"已采集 N 条"）一起更新 */
async function refreshFragments() {
  await Promise.all([loadFragments(true), refreshOverview()])
}

/**
 * 每 5 分钟自动刷新首屏片段。
 *
 * 跳过三种情况：页面在后台、正在加载、用户已点过「加载更多」（避免把列表打回第一页）。
 */
function autoRefreshFragments() {
  if (typeof document !== 'undefined' && document.visibilityState !== 'visible') {
    return
  }
  if (loadingFragments.value || loadingMoreFragments.value) {
    return
  }
  if (fragments.value.length > FRAGMENT_PAGE_SIZE) {
    return
  }
  void loadFragments(true, true)
}

let fragmentPollTimer: ReturnType<typeof setInterval> | null = null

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
    loadAiAvailability(),
    loadQqLogin(),
    listLexicon()
      .then((res) => {
        lexicon.value = res
      })
      .catch(() => {}),
  ])
  // 每 5 分钟自动刷新首屏片段（页面隐藏/正在加载/已展开分页时自动跳过）
  fragmentPollTimer = setInterval(autoRefreshFragments, 5 * 60 * 1000)
})

onBeforeUnmount(() => {
  stopSpeechInput(false)
  stopQqLoginPoll()
  if (fragmentPollTimer) {
    clearInterval(fragmentPollTimer)
    fragmentPollTimer = null
  }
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
          将零碎文本、聊天截图与通知收敛为标准片段，先规则初筛，再送入待办识别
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
        <div class="kpi-cell__label">规则未命中</div>
        <div class="kpi-cell__val">{{ stats.prefilterDroppedFragments }}</div>
        <div class="kpi-cell__sub">未命中规则特征</div>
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
        <h2 class="g-card__title ingest-card-title">快速投递</h2>
        <div class="channel-tabs" role="tablist" aria-label="采集通道">
          <button
            v-for="cfg in CHANNEL_CONFIGS"
            :key="cfg.tab"
            type="button"
            role="tab"
            class="channel-tab"
            :class="{ 'is-active': activeTab === cfg.tab, 'is-disabled': cfg.disabled }"
            :aria-selected="activeTab === cfg.tab"
            :disabled="cfg.disabled"
            :title="cfg.disabled ? '暂未开放' : undefined"
            @click="selectChannelTab(cfg)"
          >
            <span>{{ cfg.label }}</span>
            <template v-if="cfg.disabled">
              <span class="channel-tab__badge">暂未开放</span>
            </template>
            <template v-else-if="statusForConfig(cfg).status === 'CONNECTED' || statusForConfig(cfg).status === 'ONLINE'">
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
          <span class="pill" :class="bannerPillClass">
            <span class="pill__dot" />
            {{ bannerPillText }}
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
                :aria-label="activeTab === 'qq' ? '查看 QQBot 能收到哪些消息' : '查看接口与通道参数'"
                :title="activeTab === 'qq' ? '查看 QQBot 能收到哪些消息' : '查看接口与通道参数'"
              >
                i
              </button>
            </template>
            <div class="tech-spec-box">
              <template v-if="activeTab === 'qq'">
                <div style="font-size: 12px; font-weight: 600; color: var(--ink)">
                  QQBot · 能收到哪些消息
                </div>
                <ul class="qqbot-scope-list">
                  <li>
                    <strong>单聊</strong>：任何人私聊机器人，消息直接进入采集
                  </li>
                  <li>
                    <strong>群聊 @</strong>：机器人在群里被 @ 时收到；没 @ 的群消息不会进来
                  </li>
                  <li>
                    <strong>群聊全量消息</strong>：需在 QQ 开放平台额外开通
                    <span class="mono">GROUP_MESSAGE_CREATE</span> 权限，否则只能收到 @ 消息
                  </li>
                  <li>
                    <strong>不接收</strong>：好友添加、机器人进群/退群等非消息事件，会被自动忽略
                  </li>
                </ul>
              </template>
              <template v-else>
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
              </template>
            </div>
          </el-popover>
        </div>

        <div class="channel-banner__right">
          <span>
            已采集 <strong class="mono" style="color: var(--ink)">{{ activeSourceStatus?.fragmentCount ?? 0 }}</strong> 条
          </span>

          <el-button
            v-if="activeSourceStatus && activeSourceStatus.authorized && activeSourceStatus.sourceId === 'WECHAT'"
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

          <div v-if="manualForm.channel === 'TEXT'" class="submode-example">
            <button type="button" class="preset-chip" @click="applyPreset(currentPreset)">
              {{ currentPreset.label }}
            </button>
            <button
              type="button"
              class="example-refresh"
              title="换一个示例"
              aria-label="换一个示例"
              @click="refreshPreset"
            >
              <svg
                width="14"
                height="14"
                viewBox="0 0 24 24"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
                stroke-linecap="round"
                stroke-linejoin="round"
                aria-hidden="true"
              >
                <path d="M21 12a9 9 0 1 1-2.64-6.36" />
                <polyline points="21 3 21 9 15 9" />
              </svg>
            </button>
          </div>

          <span v-else class="field-hint">
            <template v-if="manualForm.channel === 'OCR'">上传或粘贴 1–5 张截图，自动识别合并文本并默认加密留存原图</template>
            <template v-else>支持上传录音自动转写（≤ {{ maxAudioMb }} MB）、浏览器听写或直接输入文本</template>
          </span>
        </div>

        <!-- TEXT -->
        <template v-if="manualForm.channel === 'TEXT'">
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
            <el-tooltip
              content="上传 MP3 / WAV / M4A 录音，单文件 ≤ 20 MB，自动转写"
              placement="bottom"
              :show-after="900"
            >
              <el-button
                type="primary"
                plain
                :loading="transcribingAudio"
                :disabled="!externalReadyFor('asr')"
                @click="audioInputRef?.click()"
              >
                {{ transcribingAudio ? '正在识别录音…' : '上传录音（≤20MB）' }}
              </el-button>
            </el-tooltip>
            <el-tooltip
              v-if="speechSupported"
              content="点击后持续收音，再次点击停止"
              placement="bottom"
              :show-after="900"
            >
              <el-button plain @click="toggleSpeechInput">
                {{ listening ? '停止听写' : '麦克风实时听写' }}
              </el-button>
            </el-tooltip>
          </div>

          <template v-if="voiceReady">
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
        </template>

        <div v-if="prefilterPreview" class="prefilter-hint">
          初筛实时预判：
          <strong :style="{ color: prefilterPreview.hit ? 'var(--pine)' : 'var(--muted)' }">
            {{ prefilterPreview.hit ? '命中待办特征，将送入抽取流程' : aiAvailable ? '规则未命中，将由 AI 判断' : '未命中待办特征，将作为普通消息过滤' }}
          </strong>
          <template v-if="prefilterPreview.matchedKeywords.length">
            · 命中线索：{{ prefilterPreview.matchedKeywords.join('、') }}
          </template>
          <template v-if="prefilterPreview.suggestedType">
            · 归类：{{ prefilterPreview.suggestedType }}
          </template>
        </div>

        <div v-if="aiPreview" class="ai-preview">
          <div class="ai-preview__head">
            <span>AI 处理结果 <span class="field-hint">可修改</span></span>
            <span class="pill" :class="{ 'pill--brand': aiModelAnalyzed }">
              {{ aiModelAnalyzed ? '模型已分析' : 'AI 未生效' }}
            </span>
          </div>
          <div v-if="aiEmptyResult" class="ai-preview__info">
            模型已分析这段内容，但没有识别出明确的待办、时间或地点，当前展示规则结果。
            可补充文本后重新处理，或直接提交让后台继续判断。
          </div>
          <div v-else-if="!aiPreview.modelUsed" class="ai-preview__warn">
            AI 未生效：{{ aiErrorText }}，当前为规则结果。
            请到「权限控制 → 大模型管理」检查配置并测试连接。
          </div>
          <div class="ai-preview__grid">
            <div class="ai-preview__field">
              <span class="ai-preview__label">任务</span>
              <el-input v-model="aiEdit.title" size="small" placeholder="任务标题" />
            </div>
            <div class="ai-preview__field">
              <span class="ai-preview__label">类型</span>
              <el-select
                v-model="aiEdit.type"
                size="small"
                clearable
                placeholder="未识别"
                style="width: 100%"
              >
                <el-option
                  v-for="item in TASK_TYPE_OPTIONS"
                  :key="item.code"
                  :label="item.label"
                  :value="item.code"
                />
              </el-select>
            </div>
            <div class="ai-preview__field">
              <span class="ai-preview__label">截止时间</span>
              <el-date-picker
                v-model="aiEdit.deadline"
                type="datetime"
                size="small"
                placeholder="可选"
                style="width: 100%"
                @change="onAiTimeChange"
              />
            </div>
            <div class="ai-preview__field">
              <span class="ai-preview__label">地点</span>
              <el-input v-model="aiEdit.place" size="small" placeholder="地点" />
            </div>
            <div class="ai-preview__field">
              <span class="ai-preview__label">开始时间</span>
              <el-date-picker
                v-model="aiEdit.windowStart"
                type="datetime"
                size="small"
                placeholder="可选"
                style="width: 100%"
                @change="onAiTimeChange"
              />
            </div>
            <div class="ai-preview__field">
              <span class="ai-preview__label">结束时间</span>
              <el-date-picker
                v-model="aiEdit.windowEnd"
                type="datetime"
                size="small"
                placeholder="可选"
                style="width: 100%"
                @change="onAiTimeChange"
              />
            </div>
            <div class="ai-preview__field">
              <span class="ai-preview__label">时间精度</span>
              <el-select v-model="aiEdit.timePrecision" size="small" style="width: 100%">
                <el-option
                  v-for="item in AI_TIME_PRECISIONS"
                  :key="item.code"
                  :label="item.name"
                  :value="item.code"
                />
              </el-select>
            </div>
            <div class="ai-preview__field">
              <span class="ai-preview__label">置信度</span>
              <span>{{ Math.round(aiPreview.confidence * 100) }}%</span>
            </div>
          </div>
          <div v-if="aiPreview.degradedReason" class="field-hint">
            未完全识别（{{ aiPreview.degradedReason }}），提交后仍可人工确认
          </div>
        </div>

        <div class="actions">
          <el-tooltip
            v-if="aiAvailable"
            :content="manualActionHint"
            placement="bottom"
            :show-after="900"
          >
            <el-button
              type="primary"
              :loading="aiProcessing || analyzingImages || (submittingManual && !submittingDirect)"
              :disabled="submittingDirect"
              @click="onManualPrimaryAction"
            >
              {{ aiButtonLabel }}
            </el-button>
          </el-tooltip>
          <el-tooltip
            content="跳过 AI 预览，直接提交原始内容；后台仍会按规则/模型异步抽取"
            placement="bottom"
            :show-after="900"
          >
            <el-button
              :type="aiAvailable ? 'default' : 'primary'"
              :loading="submittingDirect"
              :disabled="analyzingImages || aiProcessing || (submittingManual && !submittingDirect)"
              @click="submitDirect"
            >
              提交信息
            </el-button>
          </el-tooltip>
        </div>
      </div>

      <!-- Tab 2: QQBot（QQ 开放平台官方机器人） -->
      <div v-else-if="activeTab === 'qq'">
        <!-- 连接异常时才提示；正常状态由顶部通道横幅承载 -->
        <div
          v-if="qqLogin?.lastError"
          class="channel-banner channel-banner--warn"
          style="margin-bottom: 12px"
        >
          <div class="channel-banner__left">
            <span class="pill pill--warn">
              <span class="pill__dot" />
              连接异常
            </span>
            <span class="channel-banner__desc">{{ qqLogin.lastError }}</span>
          </div>
          <div class="channel-banner__right">
            <el-button size="small" :loading="qqReconnecting" @click="reconnectQqBot">
              重新连接
            </el-button>
          </div>
        </div>

        <div v-if="qqHasCredential" class="stack">
          <div class="field-grid-3">
            <div>
              <label class="input-label">AppID</label>
              <el-input :model-value="qqLogin?.appId || '—'" readonly @focus="selectInputText" />
            </div>
            <div>
              <label class="input-label">AppSecret</label>
              <el-input :model-value="qqLogin?.appSecretHint || '********'" readonly @focus="selectInputText" />
            </div>
            <div>
              <label class="input-label">绑定手机号</label>
              <el-input :model-value="qqLogin?.bindPhone || '当前登录账号'" readonly @focus="selectInputText" />
            </div>
          </div>
          <div class="actions">
            <el-button type="danger" plain @click="qqLogout">退出 QQBot</el-button>
          </div>
        </div>

        <div v-else class="stack">
          <div class="field-grid-3">
            <div>
              <label class="input-label">AppID</label>
              <el-input v-model="qqLoginForm.appId" placeholder="开放平台机器人 AppID（纯数字）" />
            </div>
            <div>
              <label class="input-label">AppSecret</label>
              <el-input
                v-model="qqLoginForm.appSecret"
                type="password"
                show-password
                placeholder="开放平台机器人 AppSecret"
              />
            </div>
            <div>
              <label class="input-label">绑定手机号（可选）</label>
              <el-input v-model="qqLoginForm.bindPhone" placeholder="事件归属手机号，默认当前登录账号" />
            </div>
          </div>
          <div class="actions">
            <el-button v-if="qqConnected" type="danger" plain @click="qqLogout">退出 QQBot</el-button>
            <el-button
              v-else
              type="primary"
              :loading="qqLoggingIn"
              @click="submitQqLogin"
            >
              登录并连接
            </el-button>
            <a class="btn-ghost" :href="QQ_OPEN_PLATFORM_URL" target="_blank" rel="noopener">
              还没有机器人？前往 QQ 开放平台 ↗
            </a>
          </div>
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
        <div
          v-if="!notifyAuthorized"
          class="channel-banner channel-banner--warn"
          style="margin-bottom: 12px"
        >
          <div class="channel-banner__left">
            <span class="pill pill--warn">
              <span class="pill__dot" />
              需要 L3 授权
            </span>
            <span class="channel-banner__desc">
              通知栏上报属于「通知感知」能力，需把授权升到 L3 后才能接收手机通知
            </span>
          </div>
          <div class="channel-banner__right">
            <button type="button" class="channel-banner__cta" @click="goToConsentTarget('L3')">
              前往开启 →
            </button>
          </div>
        </div>

        <div style="margin-top: 12px">
          <div v-for="(item, idx) in notifyItems" :key="idx" class="notify-item-card">
            <el-input v-model="item.appPackage" placeholder="应用包名如 com.tencent.mm" size="small" />
            <el-input v-model="item.title" placeholder="通知标题" size="small" />
            <el-input v-model="item.text" placeholder="通知正文" size="small" />
            <button type="button" class="btn-text-danger" @click="removeNotifyRow(idx)">删除</button>
          </div>
        </div>
        <div class="actions">
          <el-button size="small" :disabled="!notifyAuthorized" @click="addNotifyRow">
            + 新增一条通知
          </el-button>
          <el-button
            type="primary"
            :disabled="!notifyAuthorized"
            :loading="submittingNotify"
            :title="notifyAuthorized ? undefined : '需要先开启 L3 通知感知授权'"
            @click="submitNotifyBatch"
          >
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
        规则未命中 {{ lastBatchResult.prefilterDroppedCount }} 条 · 非白名单忽略 {{ lastBatchResult.scopeFilteredCount }} 条
      </div>
    </div>

    <!-- 已采集消息片段 -->
    <div class="g-card">
      <div class="g-card__head">
        <div class="g-card__title-group">
          <h2 class="g-card__title ingest-card-title">已采集消息片段</h2>
          <span class="pill pill--mono">{{ stats?.totalFragments ?? fragments.length }}</span>
        </div>

        <div class="fragment-toolbar">
          <el-select v-model="filterSource" size="small" style="width: 120px" @change="loadFragments(true)">
            <el-option label="全部来源" value="" />
            <el-option label="手动" value="MANUAL" />
            <el-option label="QQ 官方" value="QQ_OFFICIAL" />
            <el-option label="微信" value="WECHAT" />
            <el-option label="通知" value="NOTIFY" />
          </el-select>
          <el-select v-model="filterPrefiltered" size="small" style="width: 148px" @change="loadFragments(true)">
            <el-option label="全部状态" value="" />
            <el-option label="已进入待办流" :value="true" />
            <el-option label="规则未命中（非待办）" :value="false" />
          </el-select>
          <el-button
            class="fragment-refresh-btn"
            size="small"
            :loading="loadingFragments || loadingMoreFragments"
            title="刷新采集片段"
            aria-label="刷新采集片段"
            @click="refreshFragments"
          >
            <svg
              v-if="!loadingFragments && !loadingMoreFragments"
              width="14"
              height="14"
              viewBox="0 0 24 24"
              fill="none"
              stroke="currentColor"
              stroke-width="2"
              stroke-linecap="round"
              stroke-linejoin="round"
              aria-hidden="true"
            >
              <path d="M21 12a9 9 0 1 1-2.64-6.36" />
              <polyline points="21 3 21 9 15 9" />
            </svg>
          </el-button>
        </div>
      </div>

      <el-empty
        v-if="!loadingFragments && fragments.length === 0"
        :description="
          filterPrefiltered === true
            ? '暂无进入待办流的片段；规则未命中的片段默认隐藏，可切换上方状态查看'
            : '暂无采集记录，可在上方选择示例消息或上传截图立即体验'
        "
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
                {{ item.prefiltered ? '已进入待办流' : '规则未命中' }}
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
    <el-dialog v-model="howItWorksVisible" title="信息采集工作原理" width="540px" class="how-dialog">
      <div class="how-steps">
        <div class="how-step">
          <div class="how-step__num">01</div>
          <div>
            <div class="how-step__title">授权与通道校验</div>
            <div class="how-step__desc">
              当前授权为 <strong>{{ currentLevelSummary }}</strong>。仅允许权限覆盖的通道进入，并按授权范围校验 QQ 群 / 通知应用白名单；未授权或已关闭的通道会直接拒绝。
            </div>
          </div>
        </div>
        <div class="how-step">
          <div class="how-step__num">02</div>
          <div>
            <div class="how-step__title">归一化、脱敏与去重</div>
            <div class="how-step__desc">
              文本、语音转写和截图 OCR 统一清洗：多张截图合并为一次提交，按「发言人：正文」拼接并忽略头像水印；发送者中的手机号、证件号脱敏，超长文本截断到 500 字；5 分钟内容指纹去重，附件 AES-GCM 加密留存。
            </div>
          </div>
        </div>
        <div class="how-step">
          <div class="how-step__num">03</div>
          <div>
            <div class="how-step__title">规则初筛 + 大模型判断</div>
            <div class="how-step__desc">
              预置校园/职场待办词典（Trie 前缀树）与时间动作正则识别取件、缴费、预约等线索。命中直接入队；未命中但已启用大模型时交给 AI 判断，未启用则作为普通消息过滤。采集页的「AI 处理」会同步跑一遍规则+模型生成预览，「提交信息」可跳过预览直接提交。
            </div>
          </div>
        </div>
        <div class="how-step">
          <div class="how-step__num">04</div>
          <div>
            <div class="how-step__title">异步抽取、任务与提醒</div>
            <div class="how-step__desc">
              片段入库留痕后写入 outbox，经事件总线异步抽取：规则结果优先、模型补齐，按置信度分流为已确认 / 待确认 / 候选；失败进入重试/死信队列，随后进入排程与提醒。已确认的 AI 预览结果会直接复用，不重复调用模型。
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
