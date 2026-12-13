<script setup lang="ts">
import { computed, ref } from 'vue'
import type {
  AiPlanPreviewItem,
  AiPlanPreviewResponse,
  ArrangeHorizonPreset,
  ArrangePoolResponse,
  CopilotMentionOption,
  CopilotTurn,
  PoolTaskItem,
  ScheduleArrangeMode,
} from '@/types/api'
import { formatDeadlineLabel, formatHm, weekdayShort } from '@/utils/scheduleDates'
import { getCategoryPalette } from '@/utils/scheduleMeta'
import ScheduleAiCopilotBox from './ScheduleAiCopilotBox.vue'

export interface AppliedSuccessBanner {
  mode: ScheduleArrangeMode
  appliedCount: number
  batchId: string | null
}

const props = defineProps<{
  mode: ScheduleArrangeMode
  horizon: ArrangeHorizonPreset
  horizonLabel: string
  customStartDate: string
  customEndDate: string
  customRangeError: string
  todayDateStr: string
  pool: ArrangePoolResponse | null
  poolLoading: boolean
  excludedIds: Set<string>
  unlockedFixedIds: Set<string>
  preview: AiPlanPreviewResponse | null
  generating: boolean
  applying: boolean
  rollingBack: boolean
  hasUnsavedRules: boolean
  lastAppliedBanner: AppliedSuccessBanner | null
  // AI Copilot 状态（仅 mode === 'AI' 生效）
  lockedTaskIds: Set<string>
  activeTempConstraints: string[]
  constraintsDirty: boolean
  chatHistory: CopilotTurn[]
  roundChangedTaskIds: Set<string>
  rememberedHabits: Set<string>
  rememberingHabit: string | null
}>()

const emit = defineEmits<{
  'update:mode': [mode: ScheduleArrangeMode]
  'update:horizon': [horizon: ArrangeHorizonPreset]
  'update:customStartDate': [date: string]
  'update:customEndDate': [date: string]
  toggleExclude: [taskId: string]
  toggleAllFlexible: [includeAll: boolean]
  unlockFixed: [taskId: string]
  relockFixed: [taskId: string]
  refreshPool: []
  generate: [payload?: { instruction: string; mentionedTaskIds: string[] }]
  refine: [payload: { instruction: string; mentionedTaskIds: string[] }]
  cancelGenerate: []
  apply: []
  discardPreview: []
  rollback: [batchId?: string]
  dismissAppliedBanner: []
  toggleLock: [taskId: string]
  removeConstraint: [index: number]
  rememberHabit: [content: string]
}>()

const copilotRef = ref<InstanceType<typeof ScheduleAiCopilotBox> | null>(null)
const fixedExpanded = ref(false)
const poolCollapsedWhilePreview = ref(false)

const HORIZONS: Array<{ value: ArrangeHorizonPreset; label: string }> = [
  { value: 'today', label: '当天' },
  { value: 'week', label: '本周' },
  { value: '7d', label: '未来 7 天' },
  { value: '14d', label: '未来 14 天' },
  { value: 'custom', label: '自选范围' },
]

const llmReady = computed(() => Boolean(props.pool?.llmReady))
const showAiCopilot = computed(() => props.mode === 'AI' && llmReady.value)
const isAiPreview = computed(() => Boolean(props.preview && props.preview.mode === 'AI'))

interface DisplayFlexibleTask extends PoolTaskItem {
  unlockedFromFixed?: boolean
}

function durationMinutesBetween(startIso: string, endIso: string): number {
  const s = new Date(startIso).getTime()
  const e = new Date(endIso).getTime()
  if (Number.isNaN(s) || Number.isNaN(e) || e <= s) return 30
  return Math.max(5, Math.round((e - s) / 60000))
}

const unlockedFixedTasks = computed<DisplayFlexibleTask[]>(() =>
  (props.pool?.fixedEvents ?? [])
    .filter((ev) => props.unlockedFixedIds.has(ev.taskId))
    .map((ev) => ({
      taskId: ev.taskId,
      title: ev.title,
      taskType: ev.taskType,
      taskTypeLabel: ev.taskTypeLabel,
      place: ev.place,
      windowStart: null,
      windowEnd: null,
      deadline: null,
      estimatedDurationMin: durationMinutesBetween(ev.start, ev.end),
      currentPlanId: ev.planId,
      currentStart: ev.start,
      currentEnd: ev.end,
      currentScheduleSource: null,
      unlockedFromFixed: true,
    })),
)

const flexibleTasks = computed<DisplayFlexibleTask[]>(() => [
  ...(props.pool?.flexibleTasks ?? []),
  ...unlockedFixedTasks.value,
])
const fixedEvents = computed(() =>
  (props.pool?.fixedEvents ?? []).filter((ev) => !props.unlockedFixedIds.has(ev.taskId)),
)
const selectedFlexibleCount = computed(
  () => flexibleTasks.value.filter((t) => !props.excludedIds.has(t.taskId)).length,
)
const allSelected = computed(
  () => flexibleTasks.value.length > 0 && selectedFlexibleCount.value === flexibleTasks.value.length,
)
const rollbackAvailable = computed(() => Boolean(props.pool?.latestRollback?.available))
const rollbackModeLabel = computed(() =>
  props.pool?.latestRollback?.mode === 'AI' ? 'AI 排程' : '规则排程',
)

const canGenerate = computed(
  () =>
    !props.poolLoading &&
    !props.generating &&
    !props.applying &&
    !(props.horizon === 'custom' && Boolean(props.customRangeError)) &&
    selectedFlexibleCount.value > 0 &&
    (props.mode === 'RULE' || llmReady.value),
)

const previewModeLabel = computed(() =>
  props.preview?.mode === 'AI' ? '✨ AI 智能排程预览' : '⚡ 快速规则排程预览',
)

/** 供 @ 引用下拉菜单使用的任务候选清单（仅含参与本次排程的弹性待办 + 固定日程参考） */
const mentionOptions = computed<CopilotMentionOption[]>(() => {
  const opts: CopilotMentionOption[] = []
  for (const t of flexibleTasks.value) {
    if (props.excludedIds.has(t.taskId)) continue
    const previewItem = props.preview?.items.find((i) => i.taskId === t.taskId)
    const meta = previewItem
      ? formatShortSlot(previewItem.newStart, previewItem.newEnd)
      : t.deadline
        ? `截止 ${formatDeadlineLabel(t.deadline)}`
        : `约 ${t.estimatedDurationMin} 分`
    opts.push({
      taskId: t.taskId,
      title: t.title,
      kind: 'FLEXIBLE',
      meta,
    })
  }
  for (const ev of fixedEvents.value) {
    opts.push({
      taskId: ev.taskId,
      title: ev.title,
      kind: 'FIXED',
      meta: formatShortSlot(ev.start, ev.end),
    })
  }
  return opts
})

function formatShortSlot(startIso: string | null, endIso: string | null): string {
  if (!startIso || !endIso) return ''
  const s = new Date(startIso)
  const e = new Date(endIso)
  if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) return ''
  return `${s.getMonth() + 1}/${s.getDate()} ${weekdayShort(s)} ${formatHm(s)}–${formatHm(e)}`
}

function diffStatusMeta(item: AiPlanPreviewItem): { label: string; cls: string } {
  if (item.newlyScheduled) return { label: '新排', cls: 'diff-badge--new' }
  if (item.changed) return { label: '调整', cls: 'diff-badge--move' }
  return { label: '保持', cls: 'diff-badge--keep' }
}

function catPalette(type?: string | null, label?: string | null) {
  return getCategoryPalette(type, label)
}

function mentionTaskFromRow(taskId: string, title: string, kind: 'FLEXIBLE' | 'FIXED', meta?: string) {
  if (!showAiCopilot.value) return
  copilotRef.value?.insertTaskMention({ taskId, title, kind, meta })
}

function clearCopilotDraft() {
  copilotRef.value?.clearDraft()
}

defineExpose({
  clearCopilotDraft,
})
</script>

<template>
  <div class="wb-col">
    <!-- 卡片 1：顶部排程控制台（AI 模式下与对话输入区合并为同一张卡片，仅保留唯一生成按钮） -->
    <section class="wb-card wb-ctrl-shell" :class="{ 'is-ai-merged': showAiCopilot }">
      <div class="wb-ctrl">
        <div class="wb-ctrl__row">
          <!-- 模式切换：未配置大模型时自动选中 RULE，AI 选项友好置灰并引导 -->
          <div class="mode-seg" role="tablist" aria-label="选择排程模式">
            <button
              type="button"
              role="tab"
              :aria-selected="mode === 'RULE'"
              class="mode-seg__btn"
              :class="{ 'is-active': mode === 'RULE' }"
              @click="emit('update:mode', 'RULE')"
            >
              <span class="mode-seg__title">⚡ 快速规则排程</span>
              <span class="mode-seg__tag">0 Token</span>
            </button>

            <button
              type="button"
              role="tab"
              :aria-selected="mode === 'AI'"
              class="mode-seg__btn"
              :class="{ 'is-active': mode === 'AI', 'is-locked': !llmReady }"
              :disabled="!llmReady"
              :title="llmReady ? '结合你的设定、排程习惯与多轮对话微调' : '未配置大模型，请前往权限控制配置'"
              @click="llmReady && emit('update:mode', 'AI')"
            >
              <span class="mode-seg__title">✨ AI 智能排程</span>
              <span v-if="!llmReady" class="mode-seg__tag mode-seg__tag--muted">需配置大模型</span>
              <span v-else class="mode-seg__tag">对话微调</span>
            </button>
          </div>

          <RouterLink v-if="!llmReady" to="/consent" class="llm-hint-link">
            去配置大模型 →
          </RouterLink>
        </div>

        <div class="wb-ctrl__row wb-ctrl__row--actions">
          <div class="horizon-group">
            <div class="horizon-seg" role="tablist" aria-label="排程时间范围">
              <button
                v-for="h in HORIZONS"
                :key="h.value"
                type="button"
                role="tab"
                :aria-selected="horizon === h.value"
                class="horizon-seg__btn"
                :class="{ 'is-active': horizon === h.value }"
                :disabled="generating"
                @click="emit('update:horizon', h.value)"
              >
                {{ h.label }}
              </button>
            </div>

            <div v-if="horizon === 'custom'" class="custom-range">
              <input
                type="date"
                class="custom-date mono"
                :value="customStartDate"
                :disabled="generating"
                aria-label="排程开始日期"
                @change="emit('update:customStartDate', ($event.target as HTMLInputElement).value)"
              />
              <span class="custom-range__sep">–</span>
              <input
                type="date"
                class="custom-date mono"
                :value="customEndDate"
                :min="customStartDate || todayDateStr"
                :disabled="generating"
                aria-label="排程结束日期"
                @change="emit('update:customEndDate', ($event.target as HTMLInputElement).value)"
              />
            </div>
            <span v-else class="horizon-range mono">{{ horizonLabel }}</span>
          </div>

          <div class="wb-ctrl__btns">
            <el-tooltip content="刷新待排池" placement="top" :show-after="250">
              <button
                type="button"
                class="wb-icon-btn"
                :class="{ 'is-spinning': poolLoading }"
                :disabled="poolLoading || generating"
                aria-label="刷新待排池"
                @click="emit('refreshPool')"
              >
                <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
                  <path d="M16.5 10a6.5 6.5 0 1 1-1.6-4.27" />
                  <path d="M16.5 3.5v3.2h-3.2" />
                </svg>
              </button>
            </el-tooltip>

            <el-tooltip
              v-if="rollbackAvailable"
              :content="pool?.latestRollback?.summary || '一键恢复至上次排程前的状态'"
              placement="top"
              :show-after="200"
            >
              <el-button
                size="small"
                class="wb-rollback-btn"
                :loading="rollingBack"
                :disabled="generating || applying"
                @click="emit('rollback')"
              >
                ↩ 撤回上次{{ rollbackModeLabel }}
              </el-button>
            </el-tooltip>

            <!-- 仅快速规则排程模式在此处显示生成按钮；AI 模式只保留下方对话区右下角唯一主按钮 -->
            <template v-if="mode === 'RULE'">
              <el-button
                v-if="generating"
                size="small"
                type="danger"
                plain
                @click="emit('cancelGenerate')"
              >
                取消生成
              </el-button>
              <el-button
                v-else
                size="small"
                type="primary"
                class="wb-gen-btn"
                :disabled="!canGenerate"
                @click="emit('generate')"
              >
                生成规则排程
              </el-button>
            </template>
          </div>
        </div>

        <p v-if="horizon === 'custom' && customRangeError" class="range-err-tip">
          {{ customRangeError }}
        </p>

        <p v-if="hasUnsavedRules" class="unsaved-tip">
          左侧设定有未保存修改，生成时会自动保存并按最新设定排程。
        </p>
      </div>

      <!-- AI 模式合并卡片下半部分：对话微调 Copilot 区（规则模式完全隐藏） -->
      <ScheduleAiCopilotBox
        v-if="showAiCopilot"
        ref="copilotRef"
        :embedded="true"
        :preview-active="isAiPreview"
        :generating="generating"
        :applying="applying"
        :can-submit-initial="canGenerate"
        :active-temp-constraints="activeTempConstraints"
        :constraints-dirty="constraintsDirty"
        :chat-history="chatHistory"
        :mention-options="mentionOptions"
        :remembered-habits="rememberedHabits"
        :remembering-habit="rememberingHabit"
        @submit-initial="(p) => emit('generate', p)"
        @submit-refine="(p) => emit('refine', p)"
        @cancel-generate="emit('cancelGenerate')"
        @remove-constraint="(idx) => emit('removeConstraint', idx)"
        @remember-habit="(c) => emit('rememberHabit', c)"
      />
    </section>

    <!-- 应用成功后的快捷横条（含一键撤回与直达「我的日程」） -->
    <div v-if="lastAppliedBanner" class="applied-banner" role="status">
      <div class="applied-banner__text">
        <span class="applied-banner__dot" aria-hidden="true">✓</span>
        <span>
          已将本次{{ lastAppliedBanner.mode === 'AI' ? ' AI 智能' : '快速规则' }}排程（共
          <strong>{{ lastAppliedBanner.appliedCount }}</strong> 项）应用到「我的日程」
        </span>
      </div>
      <div class="applied-banner__actions">
        <RouterLink to="/calendar" class="applied-banner__link">
          去「我的日程」查看 →
        </RouterLink>
        <el-button
          v-if="lastAppliedBanner.batchId && rollbackAvailable"
          size="small"
          :loading="rollingBack"
          @click="emit('rollback', lastAppliedBanner.batchId ?? undefined)"
        >
          ↩ 撤回本次排程
        </el-button>
        <button
          type="button"
          class="applied-banner__close"
          aria-label="关闭提示"
          @click="emit('dismissAppliedBanner')"
        >
          ×
        </button>
      </div>
    </div>

    <!-- 生成/微调中轻量状态条 -->
    <section v-if="generating" class="wb-card gen-banner">
      <span class="gen-banner__pulse" aria-hidden="true" />
      <div class="gen-banner__text">
        <strong>
          {{
            mode === 'AI'
              ? isAiPreview
                ? 'AI 正在按你的对话要求与锁定项微调方案…'
                : 'AI 正在结合你的设定、诉求与习惯规划方案…'
              : '正在按你的排程设定计算方案…'
          }}
        </strong>
        <span>方案先经过硬护栏校验并以 Diff 对比呈现，经你确认后才会写入「我的日程」。</span>
      </div>
    </section>

    <!-- 卡片 2：统一方案对比预览（Diff 始终作为主角；规则与 AI 均先预览再应用） -->
    <section v-if="preview" class="wb-card diff-card" :class="{ 'is-busy': generating }">
      <header class="diff-card__head">
        <div class="diff-card__head-top">
          <div class="diff-card__title-wrap">
            <span
              class="mode-pill"
              :class="preview.mode === 'AI' ? 'mode-pill--ai' : 'mode-pill--rule'"
            >
              {{ previewModeLabel }}
            </span>
            <h3 class="diff-card__summary">{{ preview.summary }}</h3>
          </div>
          <div class="diff-stats mono">
            <span v-if="roundChangedTaskIds.size > 0 && isAiPreview" class="stat-num stat-num--round">
              本轮微调 {{ roundChangedTaskIds.size }}
            </span>
            <span v-if="lockedTaskIds.size > 0 && isAiPreview" class="stat-num stat-num--lock">
              📌 已锁定 {{ lockedTaskIds.size }}
            </span>
            <span v-if="preview.stats.addedCount > 0" class="stat-num stat-num--new">
              新排 {{ preview.stats.addedCount }}
            </span>
            <span v-if="preview.stats.movedCount > 0" class="stat-num stat-num--move">
              调整 {{ preview.stats.movedCount }}
            </span>
            <span v-if="preview.stats.unchangedCount > 0" class="stat-num">
              保持 {{ preview.stats.unchangedCount }}
            </span>
            <span v-if="preview.stats.correctedCount > 0" class="stat-num stat-num--warn">
              护栏修正 {{ preview.stats.correctedCount }}
            </span>
            <span v-if="(preview.stats.excludedCount ?? 0) > 0" class="stat-num">
              已排除 {{ preview.stats.excludedCount }}
            </span>
          </div>
        </div>

        <div v-if="preview.matchedHabits.length > 0" class="diff-capsules">
          <span v-for="cap in preview.matchedHabits" :key="cap" class="diff-capsule">
            {{ cap }}
          </span>
        </div>

        <!-- 若无对话记录但首轮直接存在冲突，在预览头部明确提示 -->
        <div
          v-if="isAiPreview && chatHistory.length === 0 && preview.conflicts && preview.conflicts.length > 0"
          class="diff-conflicts"
        >
          <div v-for="(c, idx) in preview.conflicts" :key="idx">⚠ {{ c }}</div>
        </div>
      </header>

      <div v-if="preview.items.length === 0" class="diff-empty">
        当前没有可写入的新增或调整排程项。
      </div>

      <ul v-else class="diff-list">
        <li
          v-for="item in preview.items"
          :key="item.taskId"
          class="diff-row"
          :class="{
            'is-unchanged': !item.changed && !item.newlyScheduled,
            'is-round-changed': isAiPreview && roundChangedTaskIds.has(item.taskId),
            'is-locked': isAiPreview && lockedTaskIds.has(item.taskId),
          }"
        >
          <div class="diff-row__main">
            <div class="diff-row__top-bar">
              <div class="diff-row__title-line">
                <span class="diff-badge" :class="diffStatusMeta(item).cls">
                  {{ diffStatusMeta(item).label }}
                </span>
                <span v-if="isAiPreview && roundChangedTaskIds.has(item.taskId)" class="round-pill">
                  本轮更新
                </span>
                <span
                  class="cat-tag"
                  :style="{
                    background: catPalette(item.taskType, item.taskTypeLabel).pillBg,
                    color: catPalette(item.taskType, item.taskTypeLabel).text,
                  }"
                >
                  {{ catPalette(item.taskType, item.taskTypeLabel).label }}
                </span>
                <span class="diff-row__title">{{ item.title }}</span>
                <span v-if="item.guardrailCorrected" class="guard-pill">护栏规则兜底</span>
              </div>

              <!-- AI 模式专属行内操作：@ 引用 + 📌 锁定（规则模式彻底隐藏） -->
              <div v-if="isAiPreview" class="diff-row__ops">
                <button
                  type="button"
                  class="row-op-btn"
                  :disabled="generating"
                  title="点击在对话输入框插入该任务引用"
                  @click="
                    mentionTaskFromRow(
                      item.taskId,
                      item.title,
                      'FLEXIBLE',
                      formatShortSlot(item.newStart, item.newEnd),
                    )
                  "
                >
                  @ 引用
                </button>
                <button
                  type="button"
                  class="row-op-btn row-op-btn--lock"
                  :class="{ 'is-locked': lockedTaskIds.has(item.taskId) }"
                  :disabled="generating"
                  :title="
                    lockedTaskIds.has(item.taskId)
                      ? '已锁定：下轮对话微调将保持此时段不动（点击取消锁定）'
                      : '满意此条排程？锁定后下轮微调绝不移动'
                  "
                  @click="emit('toggleLock', item.taskId)"
                >
                  {{ lockedTaskIds.has(item.taskId) ? '📌 已锁定' : '📌 锁定' }}
                </button>
              </div>
            </div>

            <div class="diff-row__time mono">
              <template v-if="item.newlyScheduled">
                <span class="time-old">待安排</span>
                <span class="time-arrow">→</span>
                <span class="time-new">{{ formatShortSlot(item.newStart, item.newEnd) }}</span>
              </template>
              <template v-else-if="item.changed">
                <span class="time-old">{{ formatShortSlot(item.oldStart, item.oldEnd) }}</span>
                <span class="time-arrow">→</span>
                <span class="time-new">{{ formatShortSlot(item.newStart, item.newEnd) }}</span>
              </template>
              <template v-else>
                <span class="time-keep">保持原时段 · {{ formatShortSlot(item.newStart, item.newEnd) }}</span>
              </template>
            </div>

            <div class="diff-row__meta">
              <span v-if="item.place" class="meta-chip">📍 {{ item.place }}</span>
              <span v-if="item.deadline" class="meta-chip meta-chip--ddl">
                ⚑ 截止 {{ formatDeadlineLabel(item.deadline) }}
              </span>
            </div>

            <!-- 真实 AI 理由（仅 AI 且非空）或规则命中标签（规则/护栏兜底） -->
            <p v-if="item.scheduleSource === 'AI' && item.aiPlanReason" class="diff-ai-reason">
              ✨ {{ item.aiPlanReason }}
            </p>
            <div v-else-if="item.matchedRules && item.matchedRules.length > 0" class="diff-rule-tags">
              <span v-for="r in item.matchedRules" :key="r" class="rule-hit-tag">
                {{ r }}
              </span>
            </div>
          </div>
        </li>
      </ul>

      <!-- 未能排入任务提示 -->
      <div v-if="preview.unscheduled && preview.unscheduled.length > 0" class="unsched-box">
        <div class="unsched-box__title">
          以下 {{ preview.unscheduled.length }} 项暂未排入（可删去冲突临时要求、放宽左侧设定或切换更长范围）：
        </div>
        <ul class="unsched-list">
          <li v-for="u in preview.unscheduled" :key="u.taskId" class="unsched-item">
            <strong>{{ u.title }}</strong>
            <span>— {{ u.reason }}</span>
            <button
              v-if="isAiPreview"
              type="button"
              class="unsched-mention"
              :disabled="generating"
              @click="mentionTaskFromRow(u.taskId, u.title, 'FLEXIBLE')"
            >
              @ 引用
            </button>
          </li>
        </ul>
      </div>

      <footer class="diff-card__foot">
        <el-button size="small" :disabled="applying || generating" @click="emit('discardPreview')">
          放弃预览
        </el-button>
        <el-button
          size="small"
          type="primary"
          :loading="applying"
          :disabled="!preview.previewId || preview.items.length === 0 || generating"
          @click="emit('apply')"
        >
          确认应用到「我的日程」
        </el-button>
      </footer>
    </section>

    <!-- 卡片 3：待排池概览（勾选临时排除不想重排的弹性任务 + 锁定固定日程清单） -->
    <section v-loading="poolLoading" class="wb-card pool-card">
      <header class="pool-card__head">
        <div class="pool-card__title-group">
          <h3 class="pool-card__title">待排池概览</h3>
          <span class="pool-stat-pill mono">
            弹性待办 {{ selectedFlexibleCount }}/{{ flexibleTasks.length }}
          </span>
          <span class="pool-stat-pill pool-stat-pill--fixed mono">
            锁定固定 {{ fixedEvents.length }}
          </span>
        </div>

        <div class="pool-card__ops">
          <button
            v-if="flexibleTasks.length > 0"
            type="button"
            class="text-op-btn"
            @click="emit('toggleAllFlexible', !allSelected)"
          >
            {{ allSelected ? '全部取消勾选' : '全选参与排程' }}
          </button>
          <button
            v-if="preview"
            type="button"
            class="text-op-btn"
            @click="poolCollapsedWhilePreview = !poolCollapsedWhilePreview"
          >
            {{ poolCollapsedWhilePreview ? '展开待排池' : '收起' }}
          </button>
        </div>
      </header>

      <div v-if="!preview || !poolCollapsedWhilePreview" class="pool-card__body">
        <div v-if="(pool?.outOfHorizonCount ?? 0) > 0" class="horizon-notice">
          <span>
            另有 <strong>{{ pool?.outOfHorizonCount }}</strong> 项远期任务位于当前时间范围之外。
          </span>
          <button
            v-if="horizon !== '14d'"
            type="button"
            class="horizon-notice__btn"
            @click="emit('update:horizon', '14d')"
          >
            切至未来 14 天 →
          </button>
        </div>

        <div v-if="flexibleTasks.length === 0" class="pool-empty">
          <p class="pool-empty__title">当前时间范围内没有待安排的弹性任务</p>
          <p class="pool-empty__sub">
            先去 <RouterLink to="/inbox" class="habit-link">待办信箱</RouterLink> 确认采集到的碎片事项，或切换上方时间范围查看。
          </p>
        </div>

        <ul v-else class="pool-list">
          <li
            v-for="task in flexibleTasks"
            :key="task.taskId"
            class="pool-item"
            :class="{
              'is-excluded': excludedIds.has(task.taskId),
              'is-unlocked-fixed': task.unlockedFromFixed,
            }"
          >
            <label class="pool-check">
              <input
                type="checkbox"
                :checked="!excludedIds.has(task.taskId)"
                @change="emit('toggleExclude', task.taskId)"
              />
            </label>
            <div class="pool-item__main">
              <div class="pool-item__top">
                <span
                  class="cat-tag"
                  :style="{
                    background: catPalette(task.taskType, task.taskTypeLabel).pillBg,
                    color: catPalette(task.taskType, task.taskTypeLabel).text,
                  }"
                >
                  {{ catPalette(task.taskType, task.taskTypeLabel).label }}
                </span>
                <span class="pool-item__title">{{ task.title }}</span>
                <span v-if="task.unlockedFromFixed" class="unlocked-pill">临时解锁</span>
                <button
                  v-if="showAiCopilot && !excludedIds.has(task.taskId)"
                  type="button"
                  class="pool-at-btn"
                  :disabled="generating"
                  title="插入到 AI 对话输入框"
                  @click="mentionTaskFromRow(task.taskId, task.title, 'FLEXIBLE', `约 ${task.estimatedDurationMin} 分`)"
                >
                  @ 引用
                </button>
                <button
                  v-if="task.unlockedFromFixed"
                  type="button"
                  class="pool-relock-btn"
                  :disabled="generating || applying"
                  title="恢复为固定日程（本次排程不再移动）"
                  @click="emit('relockFixed', task.taskId)"
                >
                  🔒 恢复锁定
                </button>
                <span class="pool-dur mono">约 {{ task.estimatedDurationMin }} 分</span>
              </div>
              <div class="pool-item__meta">
                <span v-if="task.currentStart && task.currentEnd" class="meta-chip mono">
                  当前：{{ formatShortSlot(task.currentStart, task.currentEnd) }}
                </span>
                <span v-else class="meta-chip meta-chip--unplanned">待安排</span>
                <span v-if="task.place" class="meta-chip">📍 {{ task.place }}</span>
                <span v-if="task.deadline" class="meta-chip meta-chip--ddl">
                  ⚑ 截止 {{ formatDeadlineLabel(task.deadline) }}
                </span>
                <span v-if="excludedIds.has(task.taskId)" class="meta-chip meta-chip--excl">
                  本次排除（保持原位）
                </span>
              </div>
            </div>
          </li>
        </ul>

        <!-- 固定日程区（只读锁定，可展开查看） -->
        <div v-if="fixedEvents.length > 0" class="fixed-sec">
          <button
            type="button"
            class="fixed-toggle"
            :aria-expanded="fixedExpanded"
            @click="fixedExpanded = !fixedExpanded"
          >
            <span>🔒 已锁定固定日程（{{ fixedEvents.length }} 项 · 排程绝不移动）</span>
            <span class="chev" :class="{ 'is-open': fixedExpanded }">▾</span>
          </button>

          <ul v-if="fixedExpanded" class="fixed-list">
            <li v-for="ev in fixedEvents" :key="ev.taskId" class="fixed-item">
              <span class="fixed-item__time mono">{{ formatShortSlot(ev.start, ev.end) }}</span>
              <span class="fixed-item__title">{{ ev.title }}</span>
              <span v-if="ev.place" class="fixed-item__place">📍 {{ ev.place }}</span>
              <div class="fixed-item__ops">
                <button
                  v-if="showAiCopilot"
                  type="button"
                  class="pool-at-btn"
                  :disabled="generating"
                  title="引用该固定日程作为时间或地点参考"
                  @click="mentionTaskFromRow(ev.taskId, ev.title, 'FIXED', formatShortSlot(ev.start, ev.end))"
                >
                  @ 引用
                </button>
                <button
                  type="button"
                  class="pool-unlock-btn"
                  :disabled="generating || applying"
                  title="临时解锁为本次可移动的弹性待办（保留原时长，不改原任务属性）"
                  @click="emit('unlockFixed', ev.taskId)"
                >
                  🔓 设为弹性
                </button>
              </div>
            </li>
          </ul>
        </div>
      </div>
    </section>
  </div>
</template>

<style scoped>
.wb-col {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.wb-card {
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  border-radius: var(--radius-card, 16px);
  box-shadow: var(--shadow-card, 0 2px 12px rgba(15, 35, 30, 0.04));
  overflow: hidden;
}

.wb-ctrl-shell {
  overflow: visible;
}

.wb-ctrl-shell.is-ai-merged {
  border-color: var(--pine-border, #cbe5dc);
}

.wb-ctrl {
  padding: 15px 18px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.custom-range {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.custom-date {
  height: 28px;
  padding: 0 7px;
  border: 1px solid var(--line-strong, #d5dfdc);
  border-radius: 7px;
  background: var(--paper, #ffffff);
  color: var(--ink, #1e293b);
  font-size: 12px;
}

.custom-date:focus {
  outline: none;
  border-color: var(--pine, #1b6b5a);
}

.custom-range__sep {
  color: var(--muted, #64748b);
  font-size: 12px;
}

.range-err-tip {
  margin: 0;
  font-size: 11.5px;
  color: #dc2626;
  padding: 5px 10px;
  border-radius: 8px;
  background: #fef2f2;
  border: 1px solid #fecaca;
}

.wb-ctrl__row {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px 14px;
}

.mode-seg {
  display: inline-flex;
  padding: 3px;
  background: #e9efed;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 11px;
  gap: 3px;
}

.mode-seg__btn {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 6px 13px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease, box-shadow 140ms ease;
}

.mode-seg__btn.is-active {
  background: var(--paper, #ffffff);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(15, 35, 30, 0.08);
}

.mode-seg__btn.is-locked {
  opacity: 0.58;
  cursor: not-allowed;
}

.mode-seg__tag {
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-size: 10.5px;
  font-weight: 600;
}

.mode-seg__tag--muted {
  background: var(--surface, #f8fafb);
  color: var(--muted, #64748b);
}

.llm-hint-link {
  font-size: 12px;
  font-weight: 600;
  color: var(--pine, #1b6b5a);
  text-decoration: none;
}

.llm-hint-link:hover {
  text-decoration: underline;
}

.horizon-group {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.horizon-seg {
  display: inline-flex;
  padding: 2px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  border-radius: 9px;
  gap: 2px;
}

.horizon-seg__btn {
  padding: 4px 10px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 12px;
  font-weight: 500;
  cursor: pointer;
}

.horizon-seg__btn.is-active {
  background: var(--paper, #ffffff);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  box-shadow: 0 1px 3px rgba(15, 35, 30, 0.06);
}

.horizon-range {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.wb-ctrl__btns {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.wb-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 30px;
  height: 30px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 8px;
  background: var(--paper, #ffffff);
  color: var(--ink-soft, #475569);
  cursor: pointer;
}

.wb-icon-btn svg {
  width: 15px;
  height: 15px;
}

.wb-icon-btn:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.wb-icon-btn.is-spinning svg {
  animation: wbSpin 0.8s linear infinite;
}

@keyframes wbSpin {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}

.wb-gen-btn {
  height: 32px;
  border-radius: 9px;
  padding: 0 14px;
  font-weight: 600;
}

.wb-rollback-btn {
  height: 32px;
  border-radius: 9px;
}

.unsaved-tip {
  margin: 0;
  font-size: 11.5px;
  color: #b45309;
  padding: 5px 10px;
  border-radius: 8px;
  background: #fffbeb;
  border: 1px solid #f2d590;
}

/* 应用成功横条 */
.applied-banner {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  padding: 11px 16px;
  border-radius: 13px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine-deep, #145346);
  font-size: 13px;
}

.applied-banner__text {
  display: flex;
  align-items: center;
  gap: 8px;
}

.applied-banner__dot {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 20px;
  height: 20px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
  font-size: 11.5px;
  font-weight: 700;
}

.applied-banner__actions {
  display: flex;
  align-items: center;
  gap: 10px;
}

.applied-banner__link {
  color: var(--pine, #1b6b5a);
  font-weight: 700;
  text-decoration: none;
}

.applied-banner__link:hover {
  text-decoration: underline;
}

.applied-banner__close {
  border: 0;
  background: transparent;
  color: var(--pine, #1b6b5a);
  font-size: 17px;
  cursor: pointer;
  line-height: 1;
}

/* 生成中状态 */
.gen-banner {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 14px 18px;
  border-color: var(--pine-border, #cbe5dc);
  background: linear-gradient(90deg, #f3faf7 0%, #ffffff 100%);
}

.gen-banner__pulse {
  width: 11px;
  height: 11px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  flex-shrink: 0;
  animation: genPulse 1.3s ease-in-out infinite;
}

@keyframes genPulse {
  0%,
  100% {
    transform: scale(1);
    box-shadow: 0 0 0 0 rgba(27, 107, 90, 0.35);
  }
  50% {
    transform: scale(1.15);
    box-shadow: 0 0 0 7px rgba(27, 107, 90, 0);
  }
}

.gen-banner__text {
  display: flex;
  flex-direction: column;
  gap: 2px;
  font-size: 13px;
  color: var(--ink, #1e293b);
}

.gen-banner__text span {
  font-size: 12px;
  color: var(--muted, #64748b);
}

/* Diff 预览卡片 */
.diff-card {
  border-color: var(--pine-border, #cbe5dc);
  transition: opacity 160ms ease;
}

.diff-card.is-busy {
  opacity: 0.65;
  pointer-events: none;
}

.diff-card__head {
  padding: 14px 18px 12px;
  background: #f7fbf9;
  border-bottom: 1px solid var(--pine-border, #cbe5dc);
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.diff-card__head-top {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px 12px;
}

.diff-card__title-wrap {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  min-width: 0;
}

.mode-pill {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 700;
  flex-shrink: 0;
}

.mode-pill--rule {
  background: #e2e8f0;
  color: #334155;
}

.mode-pill--ai {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.diff-card__summary {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.diff-stats {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.stat-num {
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  font-size: 11px;
  color: var(--muted, #64748b);
}

.stat-num--round {
  background: var(--pine, #1b6b5a);
  border-color: var(--pine, #1b6b5a);
  color: #ffffff;
  font-weight: 600;
}

.stat-num--lock {
  background: #f1f5f9;
  border-color: #cbd5e1;
  color: #334155;
  font-weight: 600;
}

.stat-num--new {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
}

.stat-num--move {
  background: #eff6ff;
  border-color: #bfdbfe;
  color: #1d4ed8;
  font-weight: 600;
}

.stat-num--warn {
  background: #fffbeb;
  border-color: #f2d590;
  color: #b45309;
  font-weight: 600;
}

.diff-capsules {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.diff-capsule {
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--paper, #ffffff);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine-deep, #145346);
  font-size: 11px;
  font-weight: 500;
}

.diff-conflicts {
  padding: 8px 11px;
  border-radius: 9px;
  background: #fffbeb;
  border: 1px solid #f2d590;
  color: #92400e;
  font-size: 12px;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.diff-empty {
  padding: 26px 18px;
  text-align: center;
  font-size: 13px;
  color: var(--muted, #64748b);
}

.diff-list {
  list-style: none;
  margin: 0;
  padding: 0;
}

.diff-row {
  padding: 12px 18px;
  border-bottom: 1px solid var(--line, #e6ecea);
  border-left: 3px solid transparent;
  transition: background-color 180ms ease, border-left-color 180ms ease;
}

.diff-row:last-child {
  border-bottom: 0;
}

.diff-row.is-unchanged {
  background: #fafcfb;
  opacity: 0.88;
}

.diff-row.is-round-changed {
  background: #f2faf6;
  border-left-color: var(--pine, #1b6b5a);
  opacity: 1;
}

.diff-row.is-locked {
  background: #f8fafc;
  border-left-color: #64748b;
  opacity: 1;
}

.diff-row__main {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.diff-row__top-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 6px 10px;
}

.diff-row__title-line {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  min-width: 0;
}

.diff-row__ops {
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}

.row-op-btn {
  padding: 2px 8px;
  border-radius: 7px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--paper, #ffffff);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
  transition: border-color 120ms ease, background-color 120ms ease, color 120ms ease;
}

.row-op-btn:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.row-op-btn--lock.is-locked {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
  font-weight: 600;
}

.diff-badge {
  padding: 1px 7px;
  border-radius: 6px;
  font-size: 11px;
  font-weight: 700;
}

.diff-badge--new {
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.diff-badge--move {
  background: #eff6ff;
  color: #1d4ed8;
}

.diff-badge--keep {
  background: var(--surface, #f8fafb);
  color: var(--muted, #64748b);
}

.round-pill {
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
  font-size: 10.5px;
  font-weight: 600;
}

.cat-tag {
  padding: 1px 6px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 600;
}

.diff-row__title {
  font-size: 13.5px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.guard-pill {
  padding: 1px 6px;
  border-radius: 999px;
  background: #fffbeb;
  border: 1px solid #f2d590;
  color: #b45309;
  font-size: 10.5px;
  font-weight: 600;
}

.diff-row__time {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
}

.time-old {
  color: var(--muted, #64748b);
  text-decoration: line-through;
}

.time-arrow {
  color: var(--pine, #1b6b5a);
  font-weight: 700;
}

.time-new {
  color: var(--pine-deep, #145346);
  font-weight: 700;
}

.time-keep {
  color: var(--ink-soft, #475569);
}

.diff-row__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.meta-chip {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.meta-chip--ddl {
  color: #b45309;
}

.meta-chip--unplanned {
  color: var(--pine, #1b6b5a);
  font-weight: 500;
}

.meta-chip--excl {
  color: #94a3b8;
  font-style: italic;
}

.diff-ai-reason {
  margin: 2px 0 0;
  padding: 6px 10px;
  border-radius: 8px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine-deep, #145346);
  font-size: 12px;
  line-height: 1.5;
}

.diff-rule-tags {
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
  margin-top: 2px;
}

.rule-hit-tag {
  padding: 1px 7px;
  border-radius: 6px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  color: var(--ink-soft, #475569);
  font-size: 11px;
}

.unsched-box {
  margin: 10px 18px 12px;
  padding: 10px 12px;
  border-radius: 10px;
  background: #fffbeb;
  border: 1px solid #f2d590;
  color: #92400e;
  font-size: 12px;
}

.unsched-box__title {
  font-weight: 600;
  margin-bottom: 5px;
}

.unsched-list {
  margin: 0;
  padding-left: 16px;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.unsched-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.unsched-mention {
  padding: 1px 7px;
  border-radius: 999px;
  border: 1px solid #f2d590;
  background: #ffffff;
  color: #b45309;
  font-family: inherit;
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
}

.unsched-mention:hover {
  background: #fef3c7;
}

.diff-card__foot {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 10px;
  padding: 12px 18px;
  border-top: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
}

/* 待排池 */
.pool-card__head {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 14px 18px;
  border-bottom: 1px solid var(--line, #e6ecea);
}

.pool-card__title-group {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.pool-card__title {
  margin: 0;
  font-size: 14.5px;
  font-weight: 700;
  color: var(--ink, #1e293b);
}

.pool-stat-pill {
  padding: 1px 8px;
  border-radius: 999px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  font-size: 11px;
  font-weight: 600;
}

.pool-stat-pill--fixed {
  background: var(--surface, #f8fafb);
  border-color: var(--line, #e6ecea);
  color: var(--muted, #64748b);
}

.pool-card__ops {
  display: flex;
  align-items: center;
  gap: 10px;
}

.text-op-btn {
  border: 0;
  background: transparent;
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.text-op-btn:hover {
  text-decoration: underline;
}

.pool-card__body {
  padding: 12px 18px 16px;
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.horizon-notice {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 11px;
  border-radius: 9px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  font-size: 12px;
  color: var(--ink-soft, #475569);
}

.horizon-notice__btn {
  border: 0;
  background: transparent;
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.pool-empty {
  text-align: center;
  padding: 24px 12px;
}

.pool-empty__title {
  margin: 0;
  font-size: 13.5px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.pool-empty__sub {
  margin: 5px 0 0;
  font-size: 12px;
  color: var(--muted, #64748b);
}

.habit-link {
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  text-decoration: none;
}

.pool-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.pool-item {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  padding: 9px 11px;
  border-radius: 10px;
  border: 1px solid var(--line, #e6ecea);
  background: #fafcfb;
  transition: opacity 140ms ease, border-color 140ms ease;
}

.pool-item:hover {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--paper, #ffffff);
}

.pool-item.is-excluded {
  opacity: 0.56;
  background: var(--surface, #f8fafb);
}

.pool-item.is-unlocked-fixed {
  border-color: #dbe8e3;
  background: #f6fbf9;
}

.unlocked-pill {
  flex-shrink: 0;
  padding: 1px 6px;
  border-radius: 999px;
  background: #fef3c7;
  color: #b45309;
  font-size: 10.5px;
  font-weight: 600;
}

.pool-relock-btn,
.pool-unlock-btn {
  flex-shrink: 0;
  padding: 1px 7px;
  border-radius: 6px;
  border: 1px solid var(--line-strong, #d5dfdc);
  background: var(--paper, #ffffff);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
  transition: border-color 140ms ease, color 140ms ease, background-color 140ms ease;
}

.pool-unlock-btn:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.pool-relock-btn:hover:not(:disabled) {
  border-color: #cbd5e1;
  background: #f1f5f9;
  color: var(--ink, #1e293b);
}

.pool-relock-btn:disabled,
.pool-unlock-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.pool-check {
  padding-top: 2px;
  cursor: pointer;
}

.pool-check input {
  width: 15px;
  height: 15px;
  accent-color: var(--pine, #1b6b5a);
  cursor: pointer;
}

.pool-item__main {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.pool-item__top {
  display: flex;
  align-items: center;
  gap: 7px;
  min-width: 0;
}

.pool-item__title {
  flex: 1;
  min-width: 0;
  font-size: 13px;
  font-weight: 600;
  color: var(--ink, #1e293b);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.pool-at-btn {
  flex-shrink: 0;
  padding: 1px 7px;
  border-radius: 6px;
  border: 1px solid var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 11px;
  font-weight: 600;
  cursor: pointer;
}

.pool-at-btn:hover:not(:disabled) {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.pool-dur {
  flex-shrink: 0;
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.pool-item__meta {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
}

.fixed-sec {
  padding-top: 8px;
  border-top: 1px dashed var(--line, #e6ecea);
}

.fixed-toggle {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: 6px 4px;
  border: 0;
  background: transparent;
  color: var(--muted, #64748b);
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.fixed-toggle:hover {
  color: var(--ink, #1e293b);
}

.chev {
  display: inline-block;
  transition: transform 150ms ease;
}

.chev.is-open {
  transform: rotate(180deg);
}

.fixed-list {
  list-style: none;
  margin: 6px 0 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.fixed-item {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  padding: 6px 10px;
  border-radius: 8px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  font-size: 12px;
  color: var(--ink-soft, #475569);
}

.fixed-item__time {
  color: var(--muted, #64748b);
}

.fixed-item__title {
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.fixed-item__place {
  color: var(--muted, #64748b);
}

.fixed-item__ops {
  margin-left: auto;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  flex-shrink: 0;
}
</style>
