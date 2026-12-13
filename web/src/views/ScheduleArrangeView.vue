<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import {
  applyArrangePlan,
  fetchArrangePool,
  fetchScheduleHabits,
  fetchSchedulePreferences,
  previewArrangePlan,
  refineArrangePlan,
  refreshScheduleHabits,
  resetSchedulePreferences,
  rollbackPlan,
  saveSchedulePreferences,
} from '@/api/plans'
import { fetchUserProfile, saveUserProfile } from '@/api/profile'
import { notifyError } from '@/api/http'
import type {
  AiPlanPreviewResponse,
  ArrangeHorizonPreset,
  ArrangePoolResponse,
  CopilotTurn,
  ScheduleArrangeMode,
  ScheduleHabitOverview,
  SchedulePreference,
  UserProfileEntry,
  UserProfileView,
} from '@/types/api'
import {
  addDays,
  dayKey,
  isSameDay,
  startOfDay,
  startOfWeekMonday,
  toOffsetIso,
} from '@/utils/scheduleDates'
import ScheduleRulesPanel from '@/components/arrange/ScheduleRulesPanel.vue'
import ScheduleArrangeWorkbench, {
  type AppliedSuccessBanner,
} from '@/components/arrange/ScheduleArrangeWorkbench.vue'

const ARRANGE_MODE_KEY = 'glean.arrange.mode'

function fallbackDefaultPreference(): SchedulePreference {
  return {
    activeStart: '08:00',
    activeEnd: '22:00',
    weekendCustomEnabled: false,
    weekendActiveStart: '09:30',
    weekendActiveEnd: '22:00',
    avoidLunch: true,
    lunchStart: '12:00',
    lunchEnd: '13:30',
    avoidDinner: true,
    dinnerStart: '17:30',
    dinnerEnd: '19:00',
    customAvoidPeriods: [],
    preferSamePlaceClustering: true,
    interBlockBufferMinutes: 15,
    samePlaceBufferMinutes: 5,
    ddlLeadDaysMin: 1,
    ddlLeadDaysMax: 2,
    ddlSafetyBufferMinutes: 30,
    maxDailyElasticMinutes: 0,
    taskDurationsMin: {
      PICKUP: 20,
      PAYMENT: 15,
      BOOKING: 30,
      RETURN: 20,
      APPOINTMENT: 60,
    },
    farDdlThresholdHours: 48,
    floatingSpreadDays: 3,
    slotAlignMinutes: 15,
    minBlockMinutes: 10,
    maxBlockMinutes: 180,
    minFallbackBufferMinutes: 5,
    allowExplicitWindowOverride: true,
    strictAvoidInAi: true,
  }
}

function deepClone<T>(value: T): T {
  return JSON.parse(JSON.stringify(value)) as T
}

function normalizeHabitKey(text: string): string {
  return text.replace(/[\s,，。；：、（）()【】[\]—–-]+/g, '').toLowerCase()
}

// ---------- 左侧：显性排程设定 + 习惯 ----------
const prefDraft = ref<SchedulePreference>(fallbackDefaultPreference())
const prefSavedJson = ref(JSON.stringify(prefDraft.value))
const prefCustomized = ref(false)
const prefLoading = ref(false)
const prefSaving = ref(false)
const prefResetting = ref(false)

const habitOverview = ref<ScheduleHabitOverview | null>(null)
const profileView = ref<UserProfileView | null>(null)
const habitRefreshing = ref(false)
const habitSaving = ref(false)

const prefDirty = computed(() => JSON.stringify(prefDraft.value) !== prefSavedJson.value)

// ---------- 右侧：排程工作台 + AI Copilot 会话 ----------
const workbenchRef = ref<InstanceType<typeof ScheduleArrangeWorkbench> | null>(null)
const mode = ref<ScheduleArrangeMode>('RULE')
const modeInitialized = ref(false)
const horizon = ref<ArrangeHorizonPreset>('7d')
const todayDateStr = dayKey(new Date())
const customStartDate = ref<string>(todayDateStr)
const customEndDate = ref<string>(dayKey(addDays(new Date(), 3)))
const customRangeError = ref<string>('')
const pool = ref<ArrangePoolResponse | null>(null)
const poolLoading = ref(false)
const excludedIds = ref<Set<string>>(new Set())
const unlockedFixedIds = ref<Set<string>>(new Set())

const preview = ref<AiPlanPreviewResponse | null>(null)
const generating = ref(false)
const applying = ref(false)
const rollingBack = ref(false)
const lastAppliedBanner = ref<AppliedSuccessBanner | null>(null)
let previewAbortController: AbortController | null = null

// AI Copilot 多轮会话状态（切换模式/视界/放弃/应用后统一重置）
const lockedTaskIds = ref<Set<string>>(new Set())
const activeTempConstraints = ref<string[]>([])
const syncedTempConstraints = ref<string[]>([])
const chatHistory = ref<CopilotTurn[]>([])
const roundChangedTaskIds = ref<Set<string>>(new Set())
const rememberedHabits = ref<Set<string>>(new Set())
const rememberingHabit = ref<string | null>(null)

const constraintsDirty = computed(
  () => JSON.stringify(activeTempConstraints.value) !== JSON.stringify(syncedTempConstraints.value),
)

const llmReady = computed(() => Boolean(pool.value?.llmReady || habitOverview.value?.llmReady))

function resetCopilotSession() {
  lockedTaskIds.value = new Set()
  activeTempConstraints.value = []
  syncedTempConstraints.value = []
  chatHistory.value = []
  roundChangedTaskIds.value = new Set()
  rememberedHabits.value = new Set()
  workbenchRef.value?.clearCopilotDraft()
}

function syncCopilotFromResponse(res: AiPlanPreviewResponse) {
  const nextConstraints = [...(res.tempConstraints ?? [])]
  activeTempConstraints.value = nextConstraints
  syncedTempConstraints.value = [...nextConstraints]
  chatHistory.value = [...(res.chatHistory ?? [])]
  roundChangedTaskIds.value = new Set(res.changedTaskIds ?? [])

  // 仅保留仍在当前预览 items 中的已锁定任务
  const itemIds = new Set(res.items.map((i) => i.taskId))
  const nextLocked = new Set<string>()
  const serverLocked = res.lockedTaskIds && res.lockedTaskIds.length > 0
    ? res.lockedTaskIds
    : Array.from(lockedTaskIds.value)
  for (const id of serverLocked) {
    if (itemIds.has(id)) nextLocked.add(id)
  }
  lockedTaskIds.value = nextLocked
}

function parseDateInput(raw: string): Date | null {
  if (!raw || !/^\d{4}-\d{2}-\d{2}$/.test(raw)) return null
  const [y, m, d] = raw.split('-').map(Number)
  const dt = new Date(y, m - 1, d, 0, 0, 0, 0)
  return Number.isNaN(dt.getTime()) ? null : dt
}

function validateCustomRange(startStr: string, endStr: string): string {
  const s = parseDateInput(startStr)
  const e = parseDateInput(endStr)
  if (!s || !e) return '请选择完整的起止日期'
  const today = startOfDay(new Date())
  if (e.getTime() < s.getTime()) return '结束日期不能早于开始日期'
  if (e.getTime() < today.getTime()) return '结束日期不能早于今天'
  const spanDays = Math.round((e.getTime() - s.getTime()) / 86_400_000) + 1
  if (spanDays > 30) return '自选范围最多支持 30 天'
  return ''
}

function computeHorizonRange(preset: ArrangeHorizonPreset): {
  from: Date
  to: Date
  label: string
} {
  const now = new Date()
  now.setSeconds(0, 0)
  const today = startOfDay(now)
  const fmt = (d: Date) => `${d.getMonth() + 1}/${d.getDate()}`

  if (preset === 'today') {
    let to = new Date(today.getFullYear(), today.getMonth(), today.getDate(), 23, 59, 59, 0)
    if (to.getTime() <= now.getTime() + 1000) {
      to = new Date(now.getTime() + 60_000)
    }
    return {
      from: now,
      to,
      label: `${fmt(today)} - ${fmt(today)}`,
    }
  }

  if (preset === 'custom') {
    const parsedStart = parseDateInput(customStartDate.value) ?? today
    const parsedEnd = parseDateInput(customEndDate.value) ?? addDays(today, 3)
    const effectiveEnd = parsedEnd.getTime() < parsedStart.getTime() ? parsedStart : parsedEnd
    const from =
      isSameDay(parsedStart, today) || parsedStart.getTime() < today.getTime()
        ? now
        : startOfDay(parsedStart)
    let to = new Date(
      effectiveEnd.getFullYear(),
      effectiveEnd.getMonth(),
      effectiveEnd.getDate(),
      23,
      59,
      59,
      0,
    )
    if (to.getTime() <= from.getTime() + 1000) {
      to = new Date(from.getTime() + 60_000)
    }
    return {
      from,
      to,
      label: `${fmt(parsedStart)} - ${fmt(effectiveEnd)}`,
    }
  }

  let endDay: Date
  if (preset === 'week') {
    endDay = addDays(startOfWeekMonday(today), 6)
  } else if (preset === '14d') {
    endDay = addDays(today, 13)
  } else {
    endDay = addDays(today, 6)
  }
  let to = new Date(endDay.getFullYear(), endDay.getMonth(), endDay.getDate(), 23, 59, 0, 0)
  if (to.getTime() <= now.getTime() + 60_000) {
    const nextDay = addDays(today, 1)
    to = new Date(nextDay.getFullYear(), nextDay.getMonth(), nextDay.getDate(), 23, 59, 0, 0)
  }
  return {
    from: now,
    to,
    label: `${fmt(now)} - ${fmt(to)}`,
  }
}

const horizonRange = computed(() => computeHorizonRange(horizon.value))

async function loadPreferences() {
  prefLoading.value = true
  try {
    const view = await fetchSchedulePreferences()
    prefDraft.value = deepClone(view.preference)
    prefSavedJson.value = JSON.stringify(view.preference)
    prefCustomized.value = view.customized
  } catch (error) {
    notifyError(error)
  } finally {
    prefLoading.value = false
  }
}

async function loadHabitsAndProfile() {
  const [habits, profile] = await Promise.all([
    fetchScheduleHabits().catch(() => null),
    fetchUserProfile().catch(() => null),
  ])
  if (habits) habitOverview.value = habits
  if (profile) profileView.value = profile
}

let poolSeq = 0

async function loadPool() {
  const seq = ++poolSeq
  poolLoading.value = true
  try {
    const range = computeHorizonRange(horizon.value)
    const data = await fetchArrangePool(toOffsetIso(range.from), toOffsetIso(range.to))
    if (seq !== poolSeq) return
    pool.value = data

    const validFixedIds = new Set(data.fixedEvents.map((ev) => ev.taskId))
    const nextUnlocked = new Set<string>()
    for (const id of unlockedFixedIds.value) {
      if (validFixedIds.has(id)) nextUnlocked.add(id)
    }
    unlockedFixedIds.value = nextUnlocked

    const validIds = new Set([
      ...data.flexibleTasks.map((t) => t.taskId),
      ...nextUnlocked,
    ])
    const nextExcluded = new Set<string>()
    for (const id of excludedIds.value) {
      if (validIds.has(id)) nextExcluded.add(id)
    }
    excludedIds.value = nextExcluded

    // 未配置大模型时强制默认 RULE，不弹任何报错；已配置时初始化恢复上次偏好
    if (!data.llmReady) {
      mode.value = 'RULE'
    } else if (!modeInitialized.value) {
      try {
        const saved = localStorage.getItem(ARRANGE_MODE_KEY)
        mode.value = saved === 'AI' ? 'AI' : 'RULE'
      } catch {
        mode.value = 'RULE'
      }
    }
    modeInitialized.value = true
  } catch (error) {
    if (seq === poolSeq) notifyError(error)
  } finally {
    if (seq === poolSeq) poolLoading.value = false
  }
}

function handleModeChange(next: ScheduleArrangeMode) {
  if (next === 'AI' && !llmReady.value) return
  mode.value = next
  preview.value = null
  resetCopilotSession()
  try {
    localStorage.setItem(ARRANGE_MODE_KEY, next)
  } catch {
    // 忽略无痕模式存储限制
  }
}

function handleHorizonChange(next: ArrangeHorizonPreset) {
  if (horizon.value === next) return
  horizon.value = next
  preview.value = null
  resetCopilotSession()
  if (next === 'custom') {
    const err = validateCustomRange(customStartDate.value, customEndDate.value)
    customRangeError.value = err
    if (err) return
  } else {
    customRangeError.value = ''
  }
  void loadPool()
}

function handleCustomDateChange(which: 'start' | 'end', value: string) {
  if (which === 'start') {
    customStartDate.value = value
  } else {
    customEndDate.value = value
  }
  const err = validateCustomRange(customStartDate.value, customEndDate.value)
  customRangeError.value = err
  preview.value = null
  resetCopilotSession()
  if (!err && horizon.value === 'custom') {
    void loadPool()
  }
}

function toggleExclude(taskId: string) {
  const next = new Set(excludedIds.value)
  if (next.has(taskId)) next.delete(taskId)
  else next.add(taskId)
  excludedIds.value = next
}

function toggleAllFlexible(includeAll: boolean) {
  if (includeAll) {
    excludedIds.value = new Set()
  } else {
    const allFlexIds = [
      ...(pool.value?.flexibleTasks ?? []).map((t) => t.taskId),
      ...(pool.value?.fixedEvents ?? [])
        .filter((ev) => unlockedFixedIds.value.has(ev.taskId))
        .map((ev) => ev.taskId),
    ]
    excludedIds.value = new Set(allFlexIds)
  }
}

function clearActivePreviewKeepDraft() {
  if (!preview.value) return
  preview.value = null
  lockedTaskIds.value = new Set()
  activeTempConstraints.value = []
  syncedTempConstraints.value = []
  chatHistory.value = []
  roundChangedTaskIds.value = new Set()
  rememberedHabits.value = new Set()
}

function unlockFixedTask(taskId: string) {
  if (generating.value || applying.value) return
  const nextUnlocked = new Set(unlockedFixedIds.value)
  nextUnlocked.add(taskId)
  unlockedFixedIds.value = nextUnlocked
  if (excludedIds.value.has(taskId)) {
    const nextExcluded = new Set(excludedIds.value)
    nextExcluded.delete(taskId)
    excludedIds.value = nextExcluded
  }
  clearActivePreviewKeepDraft()
}

function relockFixedTask(taskId: string) {
  if (generating.value || applying.value) return
  if (!unlockedFixedIds.value.has(taskId)) return
  const nextUnlocked = new Set(unlockedFixedIds.value)
  nextUnlocked.delete(taskId)
  unlockedFixedIds.value = nextUnlocked
  if (excludedIds.value.has(taskId)) {
    const nextExcluded = new Set(excludedIds.value)
    nextExcluded.delete(taskId)
    excludedIds.value = nextExcluded
  }
  clearActivePreviewKeepDraft()
}

function toggleLock(taskId: string) {
  const next = new Set(lockedTaskIds.value)
  if (next.has(taskId)) next.delete(taskId)
  else next.add(taskId)
  lockedTaskIds.value = next
}

function removeConstraint(index: number) {
  const next = [...activeTempConstraints.value]
  next.splice(index, 1)
  activeTempConstraints.value = next
}

async function handleSavePreferences(silentSuccess = false): Promise<boolean> {
  prefSaving.value = true
  try {
    const view = await saveSchedulePreferences(prefDraft.value)
    prefDraft.value = deepClone(view.preference)
    prefSavedJson.value = JSON.stringify(view.preference)
    prefCustomized.value = view.customized
    if (!silentSuccess) {
      ElMessage.success('排程设定已保存')
    }
    void loadPool()
    return true
  } catch (error) {
    notifyError(error)
    return false
  } finally {
    prefSaving.value = false
  }
}

async function handleResetPreferences() {
  try {
    await ElMessageBox.confirm('确定将所有基础设定与高级规则恢复为系统默认值吗？', '恢复默认设定', {
      confirmButtonText: '恢复默认',
      cancelButtonText: '取消',
      type: 'warning',
    })
  } catch {
    return
  }

  prefResetting.value = true
  try {
    const view = await resetSchedulePreferences()
    prefDraft.value = deepClone(view.preference)
    prefSavedJson.value = JSON.stringify(view.preference)
    prefCustomized.value = view.customized
    preview.value = null
    resetCopilotSession()
    ElMessage.success('已恢复系统默认排程设定')
    void loadPool()
  } catch (error) {
    notifyError(error)
  } finally {
    prefResetting.value = false
  }
}

function cancelGenerate() {
  if (previewAbortController) {
    previewAbortController.abort()
    previewAbortController = null
  }
  generating.value = false
}

async function handleGenerate(payload?: { instruction: string; mentionedTaskIds: string[] }) {
  if (generating.value || applying.value) return

  // 若左侧规则有未保存修改，先自动保存，保证「所见即所排」
  if (prefDirty.value) {
    const ok = await handleSavePreferences(true)
    if (!ok) return
  }

  cancelGenerate()
  preview.value = null
  lastAppliedBanner.value = null
  resetCopilotSession()

  const controller = new AbortController()
  previewAbortController = controller
  generating.value = true
  const activeMode: ScheduleArrangeMode = mode.value === 'AI' && llmReady.value ? 'AI' : 'RULE'
  try {
    const range = computeHorizonRange(horizon.value)
    const res = await previewArrangePlan(
      {
        mode: activeMode,
        from: toOffsetIso(range.from),
        to: toOffsetIso(range.to),
        excludedTaskIds: Array.from(excludedIds.value),
        instruction: activeMode === 'AI' ? (payload?.instruction || null) : null,
        mentionedTaskIds: activeMode === 'AI' ? (payload?.mentionedTaskIds ?? []) : [],
        unlockedFixedTaskIds: Array.from(unlockedFixedIds.value),
      },
      controller.signal,
    )
    if (controller.signal.aborted) return
    preview.value = res
    if (res.mode === 'AI') {
      syncCopilotFromResponse(res)
    }
  } catch (error: unknown) {
    if (controller.signal.aborted) return
    const errObj = error as { name?: string; code?: string } | null
    if (errObj?.name === 'CanceledError' || errObj?.code === 'ERR_CANCELED') {
      return
    }
    notifyError(error)
  } finally {
    if (previewAbortController === controller) {
      previewAbortController = null
    }
    generating.value = false
  }
}

async function handleRefine(payload: { instruction: string; mentionedTaskIds: string[] }) {
  const cur = preview.value
  if (!cur?.previewId || cur.mode !== 'AI' || generating.value || applying.value) return

  // 若用户在微调中途改了左侧设定，先自动保存确保护栏与规则同步
  if (prefDirty.value) {
    const ok = await handleSavePreferences(true)
    if (!ok) return
  }

  cancelGenerate()
  const controller = new AbortController()
  previewAbortController = controller
  generating.value = true
  try {
    const res = await refineArrangePlan(
      {
        previewId: cur.previewId,
        instruction: payload.instruction || null,
        lockedTaskIds: Array.from(lockedTaskIds.value),
        activeTempConstraints: [...activeTempConstraints.value],
        mentionedTaskIds: payload.mentionedTaskIds,
      },
      controller.signal,
    )
    if (controller.signal.aborted) return
    preview.value = res
    syncCopilotFromResponse(res)
  } catch (error: unknown) {
    if (controller.signal.aborted) return
    const errObj = error as { name?: string; code?: string } | null
    if (errObj?.name === 'CanceledError' || errObj?.code === 'ERR_CANCELED') {
      return
    }
    notifyError(error)
  } finally {
    if (previewAbortController === controller) {
      previewAbortController = null
    }
    generating.value = false
  }
}

function handleDiscardPreview() {
  preview.value = null
  resetCopilotSession()
}

async function handleApply() {
  const cur = preview.value
  if (!cur?.previewId || applying.value) return
  applying.value = true
  try {
    const res = await applyArrangePlan(cur.previewId)
    preview.value = null
    unlockedFixedIds.value = new Set()
    resetCopilotSession()
    lastAppliedBanner.value = {
      mode: res.mode ?? cur.mode ?? mode.value,
      appliedCount: res.appliedCount,
      batchId: res.batchId,
    }
    ElMessage.success(`已应用排程方案（共 ${res.appliedCount} 项）`)
    await loadPool()
  } catch (error) {
    notifyError(error)
  } finally {
    applying.value = false
  }
}

async function handleRollback(batchId?: string) {
  if (rollingBack.value) return
  rollingBack.value = true
  try {
    const res = await rollbackPlan(batchId)
    preview.value = null
    unlockedFixedIds.value = new Set()
    resetCopilotSession()
    lastAppliedBanner.value = null
    ElMessage.success(
      `已撤回上次${res.mode === 'AI' ? ' AI 排程' : '规则排程'}（恢复 ${res.restoredCount} 项）`,
    )
    await loadPool()
  } catch (error) {
    notifyError(error)
  } finally {
    rollingBack.value = false
  }
}

async function handleRefreshHabits() {
  if (habitRefreshing.value || !llmReady.value) return
  habitRefreshing.value = true
  try {
    const res = await refreshScheduleHabits()
    ElMessage.success(res.summary || '排程习惯已刷新')
    await loadHabitsAndProfile()
  } catch (error) {
    notifyError(error)
  } finally {
    habitRefreshing.value = false
  }
}

async function handleSaveHabits(payload: { enabled: boolean; habitEntries: UserProfileEntry[] }) {
  habitSaving.value = true
  try {
    const existingOther = (profileView.value?.entries ?? []).filter(
      (e) => e.category !== 'SCHEDULE_HABIT',
    )
    const mergedEntries = [
      ...existingOther.map((e) => ({
        id: e.id,
        category: e.category,
        content: e.content,
        source: e.source,
        locked: e.locked,
      })),
      ...payload.habitEntries.map((e) => ({
        id: e.id,
        category: 'SCHEDULE_HABIT' as const,
        content: e.content,
        source: e.source ?? 'MANUAL',
        locked: Boolean(e.locked),
      })),
    ]
    const nextEnabled = mergedEntries.length === 0 ? false : payload.enabled
    const saved = await saveUserProfile({
      enabled: nextEnabled,
      entries: mergedEntries,
    })
    profileView.value = saved
    await loadHabitsAndProfile()
    ElMessage.success('排程习惯已同步保存至用户信息库')
  } catch (error) {
    notifyError(error)
  } finally {
    habitSaving.value = false
  }
}

/**
 * 一键记住 AI 识别出的长期排程习惯：
 * 按决策 2 写入 UserProfileStore（source: 'AI_LEARNED', locked: true），若信息库未开启且大模型已就绪自动置 enabled=true。
 */
async function handleRememberHabit(content: string) {
  const clean = content.trim()
  if (!clean || rememberingHabit.value) return
  rememberingHabit.value = clean
  try {
    const latest = (await fetchUserProfile().catch(() => null)) ?? profileView.value
    const existingEntries = latest?.entries ?? []
    const normNew = normalizeHabitKey(clean)
    const alreadyExists = existingEntries.some(
      (e) => e.category === 'SCHEDULE_HABIT' && normalizeHabitKey(e.content) === normNew,
    )
    if (alreadyExists) {
      const nextSet = new Set(rememberedHabits.value)
      nextSet.add(clean)
      rememberedHabits.value = nextSet
      ElMessage.info('该习惯已在左侧「AI 排程习惯」中')
      return
    }

    const nextEntries = [
      ...existingEntries.map((e) => ({
        id: e.id,
        category: e.category,
        content: e.content,
        source: e.source,
        locked: e.locked,
      })),
      {
        category: 'SCHEDULE_HABIT' as const,
        content: clean,
        source: 'AI_LEARNED' as const,
        locked: true,
      },
    ]

    const saved = await saveUserProfile({
      enabled: true,
      entries: nextEntries,
    })
    profileView.value = saved
    const nextSet = new Set(rememberedHabits.value)
    nextSet.add(clean)
    rememberedHabits.value = nextSet
    await loadHabitsAndProfile()
    ElMessage.success('已记住为长期排程习惯并锁定，左侧习惯栏已同步更新')
  } catch (error) {
    notifyError(error)
  } finally {
    rememberingHabit.value = null
  }
}

onMounted(() => {
  void Promise.all([loadPreferences(), loadPool(), loadHabitsAndProfile()])
})

onBeforeUnmount(() => {
  cancelGenerate()
})
</script>

<template>
  <section class="arrange-page">
    <header class="arrange-head">
      <h1 class="arrange-head__title">日程安排</h1>
      <RouterLink to="/calendar" class="arrange-head__back">
        ← 返回我的日程
      </RouterLink>
    </header>

    <div class="arrange-grid">
      <ScheduleRulesPanel
        v-model="prefDraft"
        :dirty="prefDirty"
        :customized="prefCustomized"
        :saving="prefSaving"
        :resetting="prefResetting"
        :loading="prefLoading"
        :llm-ready="llmReady"
        :habit-overview="habitOverview"
        :profile-view="profileView"
        :habit-refreshing="habitRefreshing"
        :habit-saving="habitSaving"
        @save="handleSavePreferences(false)"
        @reset="handleResetPreferences"
        @refresh-habits="handleRefreshHabits"
        @save-habits="handleSaveHabits"
      />

      <ScheduleArrangeWorkbench
        ref="workbenchRef"
        :mode="mode"
        :horizon="horizon"
        :horizon-label="horizonRange.label"
        :custom-start-date="customStartDate"
        :custom-end-date="customEndDate"
        :custom-range-error="customRangeError"
        :today-date-str="todayDateStr"
        :pool="pool"
        :pool-loading="poolLoading"
        :excluded-ids="excludedIds"
        :unlocked-fixed-ids="unlockedFixedIds"
        :preview="preview"
        :generating="generating"
        :applying="applying"
        :rolling-back="rollingBack"
        :has-unsaved-rules="prefDirty"
        :last-applied-banner="lastAppliedBanner"
        :locked-task-ids="lockedTaskIds"
        :active-temp-constraints="activeTempConstraints"
        :constraints-dirty="constraintsDirty"
        :chat-history="chatHistory"
        :round-changed-task-ids="roundChangedTaskIds"
        :remembered-habits="rememberedHabits"
        :remembering-habit="rememberingHabit"
        @update:mode="handleModeChange"
        @update:horizon="handleHorizonChange"
        @update:custom-start-date="(v) => handleCustomDateChange('start', v)"
        @update:custom-end-date="(v) => handleCustomDateChange('end', v)"
        @toggle-exclude="toggleExclude"
        @toggle-all-flexible="toggleAllFlexible"
        @unlock-fixed="unlockFixedTask"
        @relock-fixed="relockFixedTask"
        @refresh-pool="loadPool"
        @generate="handleGenerate"
        @refine="handleRefine"
        @cancel-generate="cancelGenerate"
        @apply="handleApply"
        @discard-preview="handleDiscardPreview"
        @rollback="handleRollback"
        @dismiss-applied-banner="lastAppliedBanner = null"
        @toggle-lock="toggleLock"
        @remove-constraint="removeConstraint"
        @remember-habit="handleRememberHabit"
      />
    </div>
  </section>
</template>

<style scoped>
.arrange-page {
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.arrange-head {
  display: flex;
  flex-wrap: wrap;
  align-items: flex-end;
  justify-content: space-between;
  gap: 10px 16px;
}

.arrange-head__title {
  margin: 0;
  font-size: 21px;
  font-weight: 700;
  letter-spacing: -0.01em;
  color: var(--ink, #1e293b);
}

.arrange-head__sub {
  margin: 4px 0 0;
  font-size: 13px;
  color: var(--muted, #64748b);
}

.arrange-head__back {
  display: inline-flex;
  align-items: center;
  padding: 6px 12px;
  border-radius: 9px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--paper, #ffffff);
  color: var(--ink-soft, #475569);
  font-size: 12.5px;
  font-weight: 600;
  text-decoration: none;
  transition: border-color 140ms ease, color 140ms ease, background-color 140ms ease;
}

.arrange-head__back:hover {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.arrange-grid {
  display: grid;
  grid-template-columns: minmax(380px, 456px) minmax(0, 1fr);
  gap: 18px;
  align-items: start;
}

@media (max-width: 1080px) {
  .arrange-grid {
    grid-template-columns: 1fr;
  }
}
</style>
