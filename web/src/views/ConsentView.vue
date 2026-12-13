<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchConsent, updateConsent } from '@/api/account'
import {
  deleteLlmConfig,
  fetchLlmConfig,
  saveLlmConfig,
  testLlmConfig,
} from '@/api/llm'
import {
  deleteUserProfile,
  fetchUserProfile,
  saveUserProfile,
} from '@/api/profile'
import { fetchScheduleHabits, refreshScheduleHabits } from '@/api/plans'
import { notifyError } from '@/api/http'
import { useFilteredAudit } from '@/composables/useFilteredAudit'
import { CONSENT_LEVEL_LABELS } from '@/constants/enums'
import { useAuthStore } from '@/stores/auth'
import { useAutoScheduleStore } from '@/stores/autoSchedule'
import { formatDateTime } from '@/utils/format'
import { AUTO_SCHEDULE_MODES, getAutoScheduleMeta } from '@/utils/inboxLabels'
import type {
  AuditItem,
  AutoScheduleMode,
  ConsentLevel,
  ConsentScope,
  ConsentUpdateResult,
  ConsentView,
  LlmConfigUpdate,
  LlmConfigView,
  LlmTestResult,
  ScheduleHabitOverview,
  UserProfileCategory,
  UserProfileSource,
  UserProfileView,
} from '@/types/api'

const auth = useAuthStore()
const autoSchedule = useAutoScheduleStore()
const route = useRoute()
const autoScheduleCardRef = ref<HTMLElement | null>(null)
const highlightAutoCard = ref(false)
const llmCardRef = ref<HTMLElement | null>(null)
const highlightLlmCard = ref(false)

const levels: Array<{ code: ConsentLevel; order: number; name: string; desc: string }> = [
  { code: 'L0', order: 0, name: '关闭', desc: '不采集任何来源，已有任务保留' },
  { code: 'L1', order: 1, name: '手动投递', desc: '文本粘贴、截图识别（默认存图）与语音转写' },
  { code: 'L2', order: 2, name: '机器人会话', desc: 'L1 加 QQ / 微信的群与单聊' },
  { code: 'L3', order: 3, name: '通知感知', desc: 'L2 加白名单应用的通知' },
]

/** OpenAI 兼容供应商预设；只用于填充默认 Base URL 与模型，仍可手改 */
const LLM_PRESETS = [
  { code: 'deepseek', name: 'DeepSeek', baseUrl: 'https://api.deepseek.com/v1', model: 'deepseek-chat' },
  {
    code: 'qwen',
    name: '通义千问',
    baseUrl: 'https://dashscope.aliyuncs.com/compatible-mode/v1',
    model: 'qwen-plus',
  },
  {
    code: 'zhipu',
    name: '智谱 GLM',
    baseUrl: 'https://open.bigmodel.cn/api/paas/v4',
    model: 'glm-4-flash',
  },
  {
    code: 'moonshot',
    name: 'Moonshot Kimi',
    baseUrl: 'https://api.moonshot.cn/v1',
    model: 'moonshot-v1-8k',
  },
  { code: 'openai', name: 'OpenAI', baseUrl: 'https://api.openai.com/v1', model: 'gpt-4o-mini' },
  {
    code: 'ollama',
    name: '本地 Ollama',
    baseUrl: 'http://127.0.0.1:11434/v1',
    model: 'qwen2.5:7b',
  },
  { code: 'env', name: '服务端环境变量（只读）', baseUrl: '', model: '' },
  { code: 'custom', name: '自定义', baseUrl: '', model: '' },
] as const

/** 用户信息库分类；与后端 UserProfileEntry 的 code 一一对应 */
const PROFILE_CATEGORIES = [
  { code: 'IDENTITY', name: '身份' },
  { code: 'PLACE', name: '地点' },
  { code: 'SCHEDULE', name: '日程' },
  { code: 'PREFERENCE', name: '偏好' },
  { code: 'SCHEDULE_HABIT', name: '排程习惯' },
  { code: 'OTHER', name: '其他' },
] as const

interface ProfileDraftEntry {
  id: string
  category: UserProfileCategory
  content: string
  source: UserProfileSource
  locked: boolean
  originalContent: string
}

const selected = ref<ConsentLevel>('L1')
const current = ref<ConsentLevel>('L1')
const loading = ref(true)
const savingLevel = ref(false)
const savingScope = ref(false)
const savingAuto = ref(false)
const updatedAt = ref<string | null>(null)

/** 大模型管理：配置落本机文件，API Key 不写库、不回显明文 */
const llmLoading = ref(true)
const llmSaving = ref(false)
const llmTesting = ref(false)
const llmClearing = ref(false)
const llmView = ref<LlmConfigView | null>(null)
const llmTestResult = ref<LlmTestResult | null>(null)
const llmApiKey = ref('')
const llm = reactive({
  enabled: false,
  provider: 'deepseek',
  baseUrl: 'https://api.deepseek.com/v1',
  model: 'deepseek-chat',
  temperature: 0,
  maxOutputTokens: 2048,
  jsonMode: true,
})

/** 用户信息库：仅在本机保存，LLM 启用后才允许打开 */
const profileLoading = ref(true)
const profileSaving = ref(false)
const profileClearing = ref(false)
const habitRefreshing = ref(false)
const habitOverview = ref<ScheduleHabitOverview | null>(null)
const profileView = ref<UserProfileView | null>(null)
const profile = reactive({
  enabled: false,
  entries: [] as ProfileDraftEntry[],
})

/** 服务端已生效的采集范围快照：保存「授权级别」时用它，避免把未保存的范围改动一起提交 */
const savedScope = ref<ConsentScope>({})
/** 自动入程规则：卡片里先选，点保存才生效 */
const pendingAutoMode = ref<AutoScheduleMode>('BALANCED')

const highlightedLevel = ref<ConsentLevel | null>(null)
const levelRefs = ref<Partial<Record<ConsentLevel, HTMLButtonElement | null>>>({})
let highlightTimer: number | undefined

const scope = reactive({
  notifyApps: [] as string[],
  qqGroups: [] as string[],
  quietHours: ['23:00', '07:00'] as string[],
})

const {
  items: auditItems,
  cursor: auditCursor,
  loading: auditLoading,
  loadingMore: auditLoadingMore,
  load: loadConsentAudit,
} = useFilteredAudit(
  [
    'consent.update',
    'consent.auto_schedule',
    'llm.config.update',
    'llm.config.delete',
    'profile.update',
    'profile.delete',
    'profile.schedule_habit.learned',
  ],
  10,
)

const selectedOrder = computed(
  () => levels.find((l) => l.code === selected.value)?.order ?? 1,
)

const llmSourceLabel = computed(() => {
  const source = llmView.value?.source
  if (source === 'LOCAL') return '本机配置'
  if (source === 'ENV') return '环境变量'
  return '未配置'
})

const llmActive = computed(
  () => llm.enabled && Boolean(llm.baseUrl.trim()) && Boolean(llm.model.trim()),
)

/** 以“已保存”的配置为准：表单里改了但没保存，不算大模型已启用 */
const llmReady = computed(
  () => Boolean(llmView.value?.enabled && llmView.value?.baseUrl && llmView.value?.model),
)

function applyLlmView(view: LlmConfigView) {
  llmView.value = view
  llm.enabled = view.enabled
  llm.provider = view.provider || 'custom'
  llm.baseUrl = view.baseUrl || ''
  llm.model = view.model || ''
  llm.temperature = typeof view.temperature === 'number' ? view.temperature : 0
  llm.maxOutputTokens = typeof view.maxOutputTokens === 'number' ? view.maxOutputTokens : 2048
  llm.jsonMode = view.jsonMode !== false
  llmApiKey.value = ''
  llmTestResult.value = null
}

function selectLlmProvider(code: string) {
  llm.provider = code
  const preset = LLM_PRESETS.find((item) => item.code === code)
  if (!preset || !preset.baseUrl) return
  llm.baseUrl = preset.baseUrl
  llm.model = preset.model
}

function llmPayload(): LlmConfigUpdate {
  return {
    ...llm,
    // 环境变量是只读来源；保存到本机时归一为自定义，避免把“只读”写进配置文件
    provider: llm.provider === 'env' ? 'custom' : llm.provider,
    apiKey: llmApiKey.value.trim() || undefined,
  }
}

function validateLlm(): boolean {
  if (!llm.baseUrl.trim() || !llm.model.trim()) {
    ElMessage.warning('请填写 Base URL 与模型名')
    return false
  }
  if (!/^https?:\/\//i.test(llm.baseUrl.trim())) {
    ElMessage.warning('Base URL 需以 http:// 或 https:// 开头')
    return false
  }
  return true
}

async function loadLlm() {
  llmLoading.value = true
  try {
    applyLlmView(await fetchLlmConfig())
  } catch (error) {
    notifyError(error)
  } finally {
    llmLoading.value = false
  }
}

async function saveLlm() {
  if (llmSaving.value || llmLoading.value) return
  if (llm.enabled && !validateLlm()) return
  llmSaving.value = true
  try {
    applyLlmView(await saveLlmConfig(llmPayload()))
    ElMessage.success('大模型配置已保存到本机')
    await Promise.all([loadConsentAudit(true), loadHabitOverview()])
    if (!llm.enabled) {
      // 关闭大模型时信息库不生效，回读一次让开关状态与实际一致
      await loadProfile()
    }
  } catch (error) {
    notifyError(error)
  } finally {
    llmSaving.value = false
  }
}

async function testLlm() {
  if (llmTesting.value) return
  if (!validateLlm()) return
  llmTesting.value = true
  llmTestResult.value = null
  try {
    const result = await testLlmConfig(llmPayload())
    llmTestResult.value = result
    if (result.ok) {
      ElMessage.success(`连接成功，耗时 ${result.latencyMs} ms`)
    } else {
      ElMessage.warning(result.message)
    }
  } catch (error) {
    notifyError(error)
  } finally {
    llmTesting.value = false
  }
}

async function clearLlm() {
  if (llmClearing.value) return
  try {
    await ElMessageBox.confirm(
      '将删除本机保存的 API Key 与模型配置，后台抽取会退回规则模式。',
      '清除大模型配置',
      { type: 'warning', confirmButtonText: '清除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  llmClearing.value = true
  try {
    applyLlmView(await deleteLlmConfig())
    ElMessage.success('已清除本机大模型配置')
    await Promise.all([loadConsentAudit(true), loadProfile(), loadHabitOverview()])
  } catch (error) {
    notifyError(error)
  } finally {
    llmClearing.value = false
  }
}

function applyProfileView(view: UserProfileView) {
  profileView.value = view
  profile.enabled = view.enabled
  profile.entries = (view.entries ?? []).map((entry) => ({
    id: entry.id || crypto.randomUUID(),
    category: entry.category || 'OTHER',
    content: entry.content || '',
    source: entry.source === 'AI_LEARNED' ? 'AI_LEARNED' : 'MANUAL',
    locked: Boolean(entry.locked),
    originalContent: entry.content || '',
  }))
}

function addProfileEntry() {
  profile.entries.push({
    id: crypto.randomUUID(),
    category: 'PLACE',
    content: '',
    source: 'MANUAL',
    locked: false,
    originalContent: '',
  })
}

function toggleLockProfileEntry(entry: ProfileDraftEntry) {
  entry.locked = !entry.locked
}

function onProfileContentChange(entry: ProfileDraftEntry) {
  // 用户修改 AI 自动学习的习惯时自动加锁，防止后续自动总结覆盖人工纠偏
  if (entry.source === 'AI_LEARNED' && entry.content.trim() !== entry.originalContent.trim()) {
    entry.locked = true
  }
}

function removeProfileEntry(index: number) {
  profile.entries.splice(index, 1)
}

async function loadHabitOverview() {
  try {
    habitOverview.value = await fetchScheduleHabits()
  } catch {
    // 排程习惯摘要拉取失败不阻塞权限页
  }
}

async function refreshHabits() {
  if (habitRefreshing.value || !llmReady.value) return
  habitRefreshing.value = true
  try {
    const res = await refreshScheduleHabits()
    if (res.skippedByUserDisabled) {
      ElMessage.info(res.summary || '用户信息库已关闭，未写入新的排程习惯')
    } else if (res.updated) {
      ElMessage.success(res.summary || `已提炼 ${res.learnedCount} 条排程习惯`)
    } else {
      ElMessage.info(res.summary || '当前排程习惯样本不足，请先正常使用改期/完成功能')
    }
    await Promise.all([loadProfile(), loadHabitOverview(), loadConsentAudit(true)])
  } catch (error) {
    notifyError(error)
  } finally {
    habitRefreshing.value = false
  }
}

async function loadProfile() {
  profileLoading.value = true
  try {
    applyProfileView(await fetchUserProfile())
  } catch (error) {
    notifyError(error)
  } finally {
    profileLoading.value = false
  }
}

async function saveProfile() {
  if (profileSaving.value || profileLoading.value) return
  if (profile.enabled && !llmReady.value) {
    ElMessage.warning('请先启用并保存大模型配置，再启用用户信息库')
    return
  }
  const entries = profile.entries
    .map((entry) => ({ ...entry, content: entry.content.trim() }))
    .filter((entry) => entry.content.length > 0)
  if (profile.enabled && entries.length === 0) {
    ElMessage.warning('启用用户信息库时至少填写一条信息')
    return
  }
  profile.entries = entries
  profileSaving.value = true
  try {
    applyProfileView(
      await saveUserProfile({
        enabled: profile.enabled,
        entries: entries.map((entry) => ({
          id: entry.id,
          category: entry.category,
          content: entry.content,
          source: entry.source,
          locked: entry.locked,
        })),
      }),
    )
    ElMessage.success('用户信息库已保存到本机')
    await loadConsentAudit(true)
  } catch (error) {
    notifyError(error)
  } finally {
    profileSaving.value = false
  }
}

async function clearProfile() {
  if (profileClearing.value) return
  try {
    await ElMessageBox.confirm(
      '将清空本机保存的用户信息库，并关闭信息库开关。',
      '清除用户信息库',
      { type: 'warning', confirmButtonText: '清除', cancelButtonText: '取消' },
    )
  } catch {
    return
  }
  profileClearing.value = true
  try {
    applyProfileView(await deleteUserProfile())
    ElMessage.success('已清除本机用户信息库')
    await loadConsentAudit(true)
  } catch (error) {
    notifyError(error)
  } finally {
    profileClearing.value = false
  }
}

function setLevelRef(code: ConsentLevel, el: unknown) {
  levelRefs.value[code] = el as HTMLButtonElement | null
}

function isIncludedLevel(order: number): boolean {
  return selectedOrder.value > 0 && order > 0 && order < selectedOrder.value
}

function levelStateText(code: ConsentLevel, order: number): string {
  if (selected.value === code) return '当前选中'
  if (isIncludedLevel(order)) return '已自动包含'
  if (code === 'L0') return '停用档位'
  return '未开启'
}

function applyView(data: ConsentView) {
  current.value = data.level
  selected.value = data.level
  updatedAt.value = data.updatedAt
  const apps = data.scope?.notifyApps
  const groups = data.scope?.qqGroups
  const quiet = data.scope?.quietHours
  scope.notifyApps = Array.isArray(apps) ? (apps as string[]) : []
  scope.qqGroups = Array.isArray(groups) ? (groups as string[]) : []
  scope.quietHours =
    Array.isArray(quiet) && quiet.length === 2 ? (quiet as string[]) : ['23:00', '07:00']
  savedScope.value = {
    notifyApps: [...scope.notifyApps],
    qqGroups: [...scope.qqGroups],
    quietHours: [...scope.quietHours],
    autoScheduleMode: data.scope?.autoScheduleMode,
  }
  autoSchedule.syncFromConsent(data.scope?.autoScheduleMode, data.updatedAt)
  pendingAutoMode.value = autoSchedule.mode
}

/** 选择自动入程档位只改本地待提交值，点保存才落库 */
function selectAutoMode(code: AutoScheduleMode) {
  if (autoSchedule.saving || savingAuto.value) return
  pendingAutoMode.value = code
}

async function load() {
  loading.value = true
  try {
    applyView(await fetchConsent())
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
  }
}

/** 降级提示：断开群 / 停止通知；也让范围表单以服务端结果为准 */
async function notifyRevoked(result: ConsentUpdateResult) {
  if (result.revoked.groups > 0 || result.revoked.apps > 0) {
    await ElMessageBox.alert(
      `将断开 ${result.revoked.groups} 个群、停止 ${result.revoked.apps} 个应用的通知。`,
      `已调整为 ${result.level}`,
      { confirmButtonText: '知道了' },
    )
  } else {
    ElMessage.success(`已调整为 ${result.level}`)
  }
}

/** 只提交授权级别：采集范围沿用服务端已生效的快照 */
async function saveLevel() {
  if (loading.value || savingLevel.value || selected.value === current.value) return
  savingLevel.value = true
  try {
    const result = await updateConsent(
      selected.value,
      { ...savedScope.value, autoScheduleMode: autoSchedule.mode },
      crypto.randomUUID(),
    )
    current.value = result.level
    selected.value = result.level
    updatedAt.value = result.effectiveAt
    await auth.refreshLevel(result.level)
    if (result.revoked.groups > 0 || result.revoked.apps > 0) {
      // 降级会清空白名单，范围表单需要回读服务端
      await load()
    }
    await loadConsentAudit(true)
    await notifyRevoked(result)
  } catch (error) {
    notifyError(error)
  } finally {
    savingLevel.value = false
  }
}

/** 只提交采集范围与免打扰：授权级别沿用已生效值 */
async function saveScope() {
  if (loading.value || savingScope.value) return
  savingScope.value = true
  try {
    const result = await updateConsent(
      current.value,
      {
        notifyApps: scope.notifyApps,
        qqGroups: scope.qqGroups,
        quietHours: scope.quietHours,
        autoScheduleMode: autoSchedule.mode,
      },
      crypto.randomUUID(),
    )
    await Promise.all([load(), loadConsentAudit(true)])
    await auth.refreshLevel(result.level)
    await notifyRevoked(result)
  } catch (error) {
    notifyError(error)
  } finally {
    savingScope.value = false
  }
}

/** 只提交自动入程规则 */
async function saveAutoMode() {
  if (savingAuto.value || autoSchedule.saving || pendingAutoMode.value === autoSchedule.mode) return
  savingAuto.value = true
  try {
    await autoSchedule.setMode(pendingAutoMode.value)
    updatedAt.value = autoSchedule.updatedAt
    savedScope.value = { ...savedScope.value, autoScheduleMode: autoSchedule.mode }
    ElMessage.success(`自动入程规则已保存为「${getAutoScheduleMeta(autoSchedule.mode).name}」`)
    await loadConsentAudit(true)
  } catch (error) {
    pendingAutoMode.value = autoSchedule.mode
    notifyError(error)
  } finally {
    savingAuto.value = false
  }
}

function triggerTargetHighlight(rawTarget: unknown) {
  if (typeof rawTarget !== 'string') return
  const normalized = rawTarget.toUpperCase() as ConsentLevel
  if (!levels.some((l) => l.code === normalized)) return

  void nextTick(() => {
    const el = levelRefs.value[normalized]
    el?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    highlightedLevel.value = normalized
    window.clearTimeout(highlightTimer)
    highlightTimer = window.setTimeout(() => {
      if (highlightedLevel.value === normalized) {
        highlightedLevel.value = null
      }
    }, 2800)
  })
}

function autoModeName(raw: unknown): string {
  if (typeof raw !== 'string' || !AUTO_SCHEDULE_MODES.some((m) => m.code === raw)) {
    return '—'
  }
  return getAutoScheduleMeta(raw).name
}

function formatAuditTitle(item: AuditItem): string {
  if (item.action === 'llm.config.update') {
    return '大模型配置更新'
  }
  if (item.action === 'llm.config.delete') {
    return '清除本机大模型配置'
  }
  if (item.action === 'profile.update') {
    return '用户信息库更新'
  }
  if (item.action === 'profile.delete') {
    return '清除本机用户信息库'
  }
  if (item.action === 'profile.schedule_habit.learned') {
    return 'AI 自动学习排程习惯'
  }
  if (item.action === 'consent.auto_schedule') {
    const from = autoModeName(item.payload?.fromMode)
    const to = autoModeName(item.payload?.toMode)
    return `自动入程规则：${from} → ${to}`
  }
  const from = item.payload?.fromLevel as string | undefined
  const to = item.payload?.toLevel as string | undefined
  if (from && to && from !== to) {
    return `授权级别调整：${from} → ${to}`
  }
  if (to) {
    return `更新采集范围与权限配置（${to}）`
  }
  return '权限配置变更'
}

function formatAuditDetail(item: AuditItem): string {
  if (item.action === 'profile.schedule_habit.learned') {
    const learned = Number(item.payload?.learnedCount ?? 0)
    const locked = Number(item.payload?.lockedCount ?? 0)
    return `提炼 ${learned} 条习惯${locked > 0 ? ` · 保留 ${locked} 条已锁定` : ''}`
  }
  if (item.action === 'profile.update' || item.action === 'profile.delete') {
    const count = Number(item.payload?.entryCount ?? 0)
    return `${count} 条信息 · ${item.payload?.enabled === true ? '已启用' : '已关闭'}`
  }
  if (item.action === 'llm.config.update' || item.action === 'llm.config.delete') {
    const provider = String(item.payload?.provider ?? '').trim()
    const model = String(item.payload?.model ?? '').trim()
    const enabled = item.payload?.enabled === true ? '启用' : '关闭'
    return [provider, model, enabled].filter(Boolean).join(' · ')
  }
  if (item.action === 'consent.auto_schedule') {
    return ''
  }
  const parts: string[] = []
  const lowering = Boolean(item.payload?.lowering)
  const revokedGroups = Number(item.payload?.revokedGroups ?? 0)
  const revokedApps = Number(item.payload?.revokedApps ?? 0)
  if (lowering && !revokedGroups && !revokedApps) {
    parts.push('降级立即生效')
  }
  if (revokedGroups > 0 || revokedApps > 0) {
    parts.push(`断开 ${revokedGroups} 个群、停止 ${revokedApps} 个应用通知`)
  }
  return parts.join(' · ')
}

function scrollToHashCard(hash: string) {
  if (hash === '#auto-schedule') {
    void nextTick(() => {
      autoScheduleCardRef.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
      highlightAutoCard.value = true
      window.setTimeout(() => {
        highlightAutoCard.value = false
      }, 2400)
    })
  } else if (hash === '#llm-config') {
    void nextTick(() => {
      llmCardRef.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
      highlightLlmCard.value = true
      window.setTimeout(() => {
        highlightLlmCard.value = false
      }, 2400)
    })
  }
}

watch(
  () => route.query.target,
  (target) => {
    if (target) triggerTargetHighlight(target)
  },
)

watch(
  () => route.hash,
  (hash) => {
    if (hash) scrollToHashCard(hash)
  },
)

onMounted(async () => {
  if (route.query.target) {
    triggerTargetHighlight(route.query.target)
  }
  await Promise.all([load(), loadConsentAudit(true), loadLlm(), loadProfile(), loadHabitOverview()])
  if (route.hash) {
    scrollToHashCard(route.hash)
  }
})

onBeforeUnmount(() => {
  window.clearTimeout(highlightTimer)
})
</script>

<template>
  <section>
    <!-- 页头区 -->
    <header class="page-head">
      <div>
        <h1 class="page-head__title">权限控制</h1>
        <p class="page-head__sub">
          采用累进授权规则：选择高级别会自动包含所有低级别能力；降级授权将立即切断对应采集通道并清空缓存白名单。
        </p>
      </div>
      <div class="page-head__extra">
        <span class="pill pill--brand">
          <span class="pill__dot" />
          当前 {{ current }} · {{ CONSENT_LEVEL_LABELS[current] ?? '' }}
        </span>
        <span v-if="updatedAt" class="field-hint mono">
          更新于 {{ formatDateTime(updatedAt) }}
        </span>
      </div>
    </header>

    <!-- 累进式权限选择器（L0–L3） -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">授权级别（L0 – L3）</h2>
          <p class="g-card__sub">点击下方任意阶梯切换目标权限，保存后即时生效</p>
        </div>
      </div>

      <div class="level-ladder" role="radiogroup" aria-label="授权级别">
        <button
          v-for="item in levels"
          :key="item.code"
          :ref="(el) => setLevelRef(item.code, el)"
          type="button"
          class="level-step"
          :class="{
            'is-selected': selected === item.code,
            'is-included': isIncludedLevel(item.order),
            'is-highlighted': highlightedLevel === item.code,
          }"
          role="radio"
          :aria-checked="selected === item.code"
          @click="selected = item.code"
        >
          <span class="level-step__rail" aria-hidden="true">
            <span class="level-step__node" />
          </span>

          <span class="level-step__code">{{ item.code }}</span>

          <span>
            <span class="level-step__title">{{ item.name }}</span>
            <span class="level-step__desc" style="display: block">{{ item.desc }}</span>
          </span>

          <span class="level-step__status">
            <span v-if="highlightedLevel === item.code && selected !== item.code" class="pill pill--warn">
              需开启此级别
            </span>
            <span
              class="pill"
              :class="{
                'pill--brand': selected === item.code || isIncludedLevel(item.order),
              }"
            >
              {{ levelStateText(item.code, item.order) }}
            </span>
          </span>
        </button>
      </div>

      <div class="actions" style="padding-top: 16px; border-top: 1px solid var(--line)">
        <el-button
          type="primary"
          :loading="savingLevel"
          :disabled="loading || savingLevel || selected === current"
          @click="saveLevel"
        >
          {{ selected === current ? '保存授权级别' : `保存授权级别（${current} → ${selected}）` }}
        </el-button>
      </div>
    </div>

    <!-- 自动入程规则（与待办收件箱实时同步） -->
    <div
      id="auto-schedule"
      ref="autoScheduleCardRef"
      class="g-card"
      :class="{ 'is-highlight-card': highlightAutoCard }"
    >
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">自动入程规则</h2>
          <p class="g-card__sub">
            控制自动写入日程与拦入待办收件箱的边界，与「待办收件箱」顶部入口实时同步
          </p>
        </div>
        <span class="pill pill--brand">
          <span class="pill__dot" />
          当前：{{ getAutoScheduleMeta(autoSchedule.mode).name }}
        </span>
        <span v-if="pendingAutoMode !== autoSchedule.mode" class="pill pill--warn">
          有未保存的切换
        </span>
      </div>

      <div class="auto-mode-grid" role="radiogroup" aria-label="自动入程档位">
        <button
          v-for="item in AUTO_SCHEDULE_MODES"
          :key="item.code"
          type="button"
          class="auto-mode-card"
          :class="{ 'is-active': pendingAutoMode === item.code }"
          :disabled="autoSchedule.saving || savingAuto"
          role="radio"
          :aria-checked="pendingAutoMode === item.code"
          @click="selectAutoMode(item.code)"
        >
          <div class="auto-mode-card__top">
            <span class="auto-mode-card__dot" aria-hidden="true" />
            <span class="auto-mode-card__name">{{ item.name }}</span>
            <span v-if="item.recommended" class="auto-mode-card__rec">推荐</span>
          </div>
          <p class="auto-mode-card__desc">{{ item.desc }}</p>
          <p class="auto-mode-card__ai">{{ item.aiPolicyHint }}</p>
        </button>
      </div>

      <div class="actions" style="padding-top: 16px; border-top: 1px solid var(--line)">
        <el-button
          type="primary"
          :loading="savingAuto"
          :disabled="loading || savingAuto || autoSchedule.saving || pendingAutoMode === autoSchedule.mode"
          @click="saveAutoMode"
        >
          保存自动入程规则
        </el-button>
      </div>
    </div>

    <!-- 大模型管理：配置保存在本机，API Key 不写库 -->
    <div
      id="llm-config"
      ref="llmCardRef"
      class="g-card"
      :class="{ 'is-highlight-card': highlightLlmCard }"
    >
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">大模型管理</h2>
          <p class="g-card__sub">
            为任务抽取配置 OpenAI 兼容的大模型；API Key 仅加密保存在本机配置目录，不进入数据库、不写入日志。
            调用模型时，待抽取文本与 Key 会发送给所选供应商。
          </p>
        </div>
        <span class="pill" :class="{ 'pill--brand': llmActive, 'pill--warn': !llmActive }">
          <span class="pill__dot" />
          {{ llmSourceLabel }}
        </span>
        <span v-if="llmView?.updatedAt" class="field-hint mono">
          更新于 {{ formatDateTime(llmView.updatedAt) }}
        </span>
      </div>

      <div class="stack field-grid-2">
        <div>
          <label class="input-label">供应商</label>
          <el-select
            v-model="llm.provider"
            style="width: 100%"
            :disabled="llmLoading || llmSaving"
            @change="selectLlmProvider"
          >
            <el-option
              v-for="item in LLM_PRESETS"
              :key="item.code"
              :label="item.name"
              :value="item.code"
              :disabled="item.code === 'env'"
            />
          </el-select>
        </div>

        <div>
          <label class="input-label">模型</label>
          <el-input
            v-model="llm.model"
            placeholder="如 deepseek-chat"
            :disabled="llmLoading || llmSaving"
          />
        </div>

        <div>
          <label class="input-label">Base URL</label>
          <el-input
            v-model="llm.baseUrl"
            placeholder="https://api.deepseek.com/v1"
            :disabled="llmLoading || llmSaving"
          />
          <div class="field-hint">需兼容 OpenAI 的 /chat/completions 协议</div>
        </div>

        <div>
          <label class="input-label">API Key</label>
          <el-input
            v-model="llmApiKey"
            type="password"
            show-password
            :disabled="llmLoading || llmSaving"
            :placeholder="
              llmView?.hasApiKey
                ? `已保存 ${llmView.apiKeyHint}，留空表示不修改`
                : 'sk-...（本地 Ollama 可留空）'
            "
          />
          <div class="field-hint">
            仅加密保存在本机
            <span class="mono">{{ llmView?.configPath || 'data/llm/用户.json' }}</span>
          </div>
        </div>

        <div>
          <label class="input-label">温度</label>
          <el-input-number
            v-model="llm.temperature"
            :min="0"
            :max="2"
            :step="0.1"
            :precision="1"
            style="width: 100%"
            :disabled="llmLoading || llmSaving"
          />
        </div>

        <div>
          <label class="input-label">最大输出 Token</label>
          <el-input-number
            v-model="llm.maxOutputTokens"
            :min="1"
            :max="8192"
            :step="50"
            style="width: 100%"
            :disabled="llmLoading || llmSaving"
          />
          <div class="field-hint">
            推理模型（如 deepseek-flash）建议 2048 以上；过低会只输出推理过程，没有最终 JSON
          </div>
        </div>
      </div>

      <div class="dnd-row">
        <div>
          <div style="font-size: 13px; font-weight: 500; color: var(--ink)">启用大模型抽取</div>
          <div class="field-hint">关闭后完全走规则抽取；开启后调用失败会自动降级到规则</div>
        </div>
        <el-switch v-model="llm.enabled" :disabled="llmLoading || llmSaving" />
      </div>

      <div class="dnd-row">
        <div>
          <div style="font-size: 13px; font-weight: 500; color: var(--ink)">JSON 模式</div>
          <div class="field-hint">部分供应商不支持 response_format，可关闭</div>
        </div>
        <el-switch v-model="llm.jsonMode" :disabled="llmLoading || llmSaving" />
      </div>

      <div
        v-if="llmTestResult"
        class="llm-test-result"
        :class="{ 'is-ok': llmTestResult.ok }"
      >
        {{
          llmTestResult.ok
            ? `连接成功 · ${llmTestResult.latencyMs} ms · ${llmTestResult.model}`
            : llmTestResult.message
        }}
      </div>

      <div class="actions" style="padding-top: 16px; border-top: 1px solid var(--line)">
        <el-button :loading="llmTesting" :disabled="llmLoading || llmSaving" @click="testLlm">
          测试连接
        </el-button>
        <el-button
          type="primary"
          :loading="llmSaving"
          :disabled="llmLoading || llmTesting"
          @click="saveLlm"
        >
          保存到本机
        </el-button>
        <el-button
          :loading="llmClearing"
          :disabled="llmLoading || llmSaving || llmView?.source !== 'LOCAL'"
          @click="clearLlm"
        >
          清除本机配置
        </el-button>
      </div>
    </div>

    <!-- 用户信息库：仅大模型启用后可开启 -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">用户信息库</h2>
          <p class="g-card__sub">
            保存身份、常用地点、日程偏好与「排程习惯」。仅在启用大模型后生效；AI 智能排程会根据你的改期/调时长行为自主总结排程习惯并标注「AI 自动学习」，你可随时锁定、编辑、删除或关闭总开关。
          </p>
        </div>
        <span
          class="pill"
          :class="{ 'pill--brand': profile.enabled, 'pill--warn': !profile.enabled }"
        >
          <span class="pill__dot" />
          {{ profile.enabled ? '已启用' : llmReady ? '未启用' : '需先启用大模型' }}
        </span>
      </div>

      <div class="dnd-row">
        <div>
          <div style="font-size: 13px; font-weight: 500; color: var(--ink)">启用用户信息库</div>
          <div class="field-hint">
            {{
              llmReady
                ? '启用后，采集到的文本会结合这些信息补全时间/地点/任务；不确定不补全'
                : '请先在“大模型管理”中启用并保存配置'
            }}
          </div>
        </div>
        <el-switch
          v-model="profile.enabled"
          :disabled="!llmReady || profileLoading || profileSaving"
        />
      </div>

      <div v-if="llmReady && habitOverview" class="habit-meta-bar">
        <span>
          排程习惯学习：已采集
          <strong class="mono">{{ habitOverview.stats.totalFeedbackCount }}</strong>
          条改期/完成样本（待提炼
          <span class="mono"
            >{{ habitOverview.stats.unsummarizedCount }}/{{ habitOverview.triggerThreshold }}</span
          >）
        </span>
        <span class="habit-meta-bar__tip">
          锁定后的习惯不会被 AI 自动覆写，修改 AI 习惯后会自动锁定
        </span>
      </div>

      <div v-if="profile.entries.length" class="profile-list">
        <div
          v-for="(entry, index) in profile.entries"
          :key="entry.id"
          class="profile-row"
          :class="{ 'is-ai-learned': entry.source === 'AI_LEARNED' }"
        >
          <el-select
            v-model="entry.category"
            style="width: 112px"
            :disabled="!llmReady || profileLoading || profileSaving"
          >
            <el-option
              v-for="item in PROFILE_CATEGORIES"
              :key="item.code"
              :label="item.name"
              :value="item.code"
            />
          </el-select>
          <div class="profile-row__input-wrap">
            <el-input
              v-model="entry.content"
              maxlength="500"
              show-word-limit
              :placeholder="
                entry.category === 'SCHEDULE_HABIT'
                  ? '例如：17:30-19:00 晚饭时段不排任务'
                  : '例如：常用取件点是南门菜鸟驿站'
              "
              :disabled="!llmReady || profileLoading || profileSaving"
              @input="onProfileContentChange(entry)"
            />
            <span v-if="entry.source === 'AI_LEARNED'" class="ai-learned-pill">
              AI 自动学习
            </span>
          </div>
          <div class="profile-row__ops">
            <el-tooltip
              v-if="entry.category === 'SCHEDULE_HABIT' || entry.source === 'AI_LEARNED'"
              :content="
                entry.locked
                  ? '已锁定：后续 AI 刷新习惯不会覆盖此条，点击可解锁'
                  : '点击锁定，防止后续 AI 自动刷新覆写此条习惯'
              "
              placement="top"
              :show-after="250"
            >
              <button
                type="button"
                class="lock-btn"
                :class="{ 'is-locked': entry.locked }"
                :disabled="!llmReady || profileLoading || profileSaving"
                @click="toggleLockProfileEntry(entry)"
              >
                {{ entry.locked ? '已锁定' : '锁定' }}
              </button>
            </el-tooltip>
            <el-button
              text
              type="danger"
              :disabled="!llmReady || profileLoading || profileSaving"
              @click="removeProfileEntry(index)"
            >
              删除
            </el-button>
          </div>
        </div>
      </div>
      <el-empty v-else description="还没有信息，添加一条吧" :image-size="60" />

      <div class="actions" style="padding-top: 16px; border-top: 1px solid var(--line)">
        <el-button
          :disabled="!llmReady || profileLoading || profileSaving"
          @click="addProfileEntry"
        >
          添加一条
        </el-button>
        <el-button
          :loading="habitRefreshing"
          :disabled="!llmReady || profileLoading || profileSaving"
          @click="refreshHabits"
        >
          刷新排程习惯
        </el-button>
        <el-button
          type="primary"
          :loading="profileSaving"
          :disabled="profileLoading || !llmReady"
          @click="saveProfile"
        >
          保存信息库
        </el-button>
        <el-button
          :loading="profileClearing"
          :disabled="
            profileLoading ||
            profileSaving ||
            !profileView ||
            (profileView.entries.length === 0 && !profileView.enabled)
          "
          @click="clearProfile"
        >
          清除信息库
        </el-button>
        <span class="field-hint">
          仅保存在本机
          <span class="mono">{{ profileView?.storagePath || 'data/profile/用户.json' }}</span>
        </span>
      </div>
    </div>

    <!-- 采集范围与免打扰 -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">采集范围与免打扰</h2>
          <p class="g-card__sub">留空表示不限制对应来源，保存后立即生效</p>
        </div>
      </div>

      <div class="stack field-grid-2">
        <div>
          <label class="input-label">通知应用包名</label>
          <el-select
            v-model="scope.notifyApps"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="输入包名后回车，例如 com.tencent.mm"
            style="width: 100%"
          />
        </div>

        <div>
          <label class="input-label">群聊白名单</label>
          <el-select
            v-model="scope.qqGroups"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="输入群号后回车"
            style="width: 100%"
          />
        </div>
      </div>

      <div class="dnd-row">
        <div>
          <div style="font-size: 13px; font-weight: 500; color: var(--ink)">免打扰时段</div>
          <div class="field-hint">静默区间内暂缓即时推送，保留数据待次日处理</div>
        </div>
        <div class="dnd-controls">
          <el-time-select
            v-model="scope.quietHours[0]"
            start="00:00"
            step="00:30"
            end="23:30"
            placeholder="开始"
            style="width: 120px"
          />
          <span style="color: var(--muted)">至</span>
          <el-time-select
            v-model="scope.quietHours[1]"
            start="00:00"
            step="00:30"
            end="23:30"
            placeholder="结束"
            style="width: 120px"
          />
        </div>
      </div>

      <div class="actions" style="padding-top: 16px; border-top: 1px solid var(--line)">
        <el-button type="primary" :loading="savingScope" :disabled="loading" @click="saveScope">
          保存采集范围
        </el-button>
      </div>
    </div>

    <!-- 权限变更记录 -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">权限变更记录</h2>
          <p class="g-card__sub">按时间倒序记录授权级别与采集范围调整</p>
        </div>
        <span class="field-hint mono">共 {{ auditItems.length }} 条记录</span>
      </div>

      <el-empty
        v-if="!auditLoading && auditItems.length === 0"
        description="暂无权限变更记录"
      />

      <ul v-else class="audit-list">
        <li v-for="item in auditItems" :key="item.id" class="audit-row">
          <span
            class="audit-row__dot"
            :class="{ 'audit-row__dot--warn': Boolean(item.payload?.lowering) }"
          />
          <span class="audit-row__time">{{ formatDateTime(item.createdAt) }}</span>
          <div class="audit-row__body">
            <span class="audit-row__title">{{ formatAuditTitle(item) }}</span>
            <span v-if="formatAuditDetail(item)" class="audit-row__detail">
              {{ formatAuditDetail(item) }}
            </span>
          </div>
          <span class="audit-row__code">{{ item.action }}</span>
        </li>
      </ul>

      <div v-if="auditCursor" class="actions">
        <el-button :loading="auditLoadingMore" @click="loadConsentAudit(false)">
          加载更多
        </el-button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.is-highlight-card {
  border-color: var(--pine, #1b6b5a);
  box-shadow: 0 0 0 3px rgba(27, 107, 90, 0.14);
  transition: box-shadow 0.3s ease, border-color 0.3s ease;
}

.auto-mode-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.auto-mode-card {
  text-align: left;
  padding: 14px 16px;
  border-radius: 12px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
  cursor: pointer;
  font-family: inherit;
  transition: border-color 0.15s ease, background-color 0.15s ease;
}

.auto-mode-card:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  background: #ffffff;
}

.auto-mode-card.is-active {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.auto-mode-card:disabled {
  opacity: 0.65;
  cursor: wait;
}

.auto-mode-card__top {
  display: flex;
  align-items: center;
  gap: 8px;
}

.auto-mode-card__dot {
  width: 13px;
  height: 13px;
  border-radius: 50%;
  border: 1.5px solid var(--line-strong, #d5dfdc);
  background: #ffffff;
  flex-shrink: 0;
}

.auto-mode-card.is-active .auto-mode-card__dot {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine, #1b6b5a);
  box-shadow: inset 0 0 0 2.5px #ffffff;
}

.auto-mode-card__name {
  font-size: 14px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.auto-mode-card__rec {
  font-size: 11px;
  font-weight: 500;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.auto-mode-card__desc {
  margin: 8px 0 0 21px;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--ink-soft, #475569);
}

.auto-mode-card__ai {
  margin: 6px 0 0 21px;
  font-size: 11.5px;
  line-height: 1.45;
  color: var(--subtle, #94a3b8);
}

.llm-test-result {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 10px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
  color: var(--muted, #64748b);
  font-size: 12.5px;
}

.llm-test-result.is-ok {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.habit-meta-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 6px 12px;
  margin-top: 10px;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  font-size: 12px;
  color: var(--pine-deep, #145346);
}

.habit-meta-bar__tip {
  color: var(--muted, #64748b);
  font-size: 11.5px;
}

.profile-list {
  margin-top: 12px;
}

.profile-row {
  display: grid;
  grid-template-columns: 112px minmax(0, 1fr) auto;
  gap: 8px;
  align-items: center;
  margin-bottom: 8px;
}

.profile-row__input-wrap {
  display: flex;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.ai-learned-pill {
  flex-shrink: 0;
  padding: 2px 7px;
  border-radius: 999px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  font-size: 11px;
  font-weight: 600;
  white-space: nowrap;
}

.profile-row__ops {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.lock-btn {
  padding: 4px 9px;
  border-radius: 7px;
  border: 1px solid var(--line-strong, #d5dfdc);
  background: var(--paper, #ffffff);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
  white-space: nowrap;
  transition: border-color 120ms ease, background-color 120ms ease, color 120ms ease;
}

.lock-btn:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
}

.lock-btn.is-locked {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
}

.lock-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

@media (max-width: 700px) {
  .profile-row {
    grid-template-columns: 1fr;
  }
}

@media (max-width: 900px) {
  .auto-mode-grid {
    grid-template-columns: 1fr;
  }
}
</style>
