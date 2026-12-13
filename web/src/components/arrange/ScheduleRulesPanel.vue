<script setup lang="ts">
import { computed, ref, watch } from 'vue'
import type {
  CustomAvoidPeriod,
  ScheduleHabitOverview,
  SchedulePreference,
  UserProfileEntry,
  UserProfileView,
} from '@/types/api'

const props = defineProps<{
  modelValue: SchedulePreference
  dirty: boolean
  customized: boolean
  saving: boolean
  resetting: boolean
  loading: boolean
  llmReady: boolean
  habitOverview: ScheduleHabitOverview | null
  profileView: UserProfileView | null
  habitRefreshing: boolean
  habitSaving: boolean
}>()

const emit = defineEmits<{
  'update:modelValue': [pref: SchedulePreference]
  save: []
  reset: []
  refreshHabits: []
  saveHabits: [payload: { enabled: boolean; habitEntries: UserProfileEntry[] }]
}>()

const WEEKDAYS = [
  { num: 1, label: '一' },
  { num: 2, label: '二' },
  { num: 3, label: '三' },
  { num: 4, label: '四' },
  { num: 5, label: '五' },
  { num: 6, label: '六' },
  { num: 7, label: '日' },
]

const TASK_TYPE_LABELS: Array<{ key: string; label: string }> = [
  { key: 'PICKUP', label: '取件' },
  { key: 'PAYMENT', label: '缴费' },
  { key: 'BOOKING', label: '预约' },
  { key: 'RETURN', label: '归还' },
  { key: 'APPOINTMENT', label: '约定' },
]

const advancedOpen = ref(false)
/** 未配置大模型时，左侧习惯区默认折叠、保持轻量不喧宾夺主；已配置大模型时默认展开 */
const habitsOpen = ref(props.llmReady)

watch(
  () => props.llmReady,
  (ready) => {
    habitsOpen.value = ready
  },
)

function clonePref(): SchedulePreference {
  return {
    ...props.modelValue,
    customAvoidPeriods: props.modelValue.customAvoidPeriods.map((p) => ({
      ...p,
      daysOfWeek: [...p.daysOfWeek],
    })),
    taskDurationsMin: { ...props.modelValue.taskDurationsMin },
  }
}

function patchPref(patch: Partial<SchedulePreference>) {
  emit('update:modelValue', { ...clonePref(), ...patch })
}

const dailyCapEnabled = computed({
  get: () => props.modelValue.maxDailyElasticMinutes > 0,
  set: (val: boolean) => {
    patchPref({ maxDailyElasticMinutes: val ? Math.max(60, props.modelValue.maxDailyElasticMinutes || 180) : 0 })
  },
})

function updateTaskDuration(typeKey: string, val: number) {
  const next = clonePref()
  next.taskDurationsMin[typeKey] = Math.max(5, Math.min(240, Math.round(val || 30)))
  emit('update:modelValue', next)
}

function addCustomAvoid() {
  if (props.modelValue.customAvoidPeriods.length >= 10) return
  const next = clonePref()
  next.customAvoidPeriods.push({
    id: `avoid-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    label: '自定义避让',
    start: '15:00',
    end: '16:00',
    daysOfWeek: [1, 2, 3, 4, 5],
    enabled: true,
  })
  emit('update:modelValue', next)
}

function removeCustomAvoid(idx: number) {
  const next = clonePref()
  next.customAvoidPeriods.splice(idx, 1)
  emit('update:modelValue', next)
}

function updateCustomAvoid(idx: number, patch: Partial<CustomAvoidPeriod>) {
  const next = clonePref()
  if (!next.customAvoidPeriods[idx]) return
  next.customAvoidPeriods[idx] = { ...next.customAvoidPeriods[idx], ...patch }
  emit('update:modelValue', next)
}

function toggleCustomAvoidDay(idx: number, dayNum: number) {
  const item = props.modelValue.customAvoidPeriods[idx]
  if (!item) return
  const set = new Set(item.daysOfWeek)
  if (set.has(dayNum)) {
    if (set.size <= 1) return // 至少保留 1 天
    set.delete(dayNum)
  } else {
    set.add(dayNum)
  }
  updateCustomAvoid(idx, { daysOfWeek: Array.from(set).sort((a, b) => a - b) })
}

function setCustomAvoidDaysPreset(idx: number, preset: 'all' | 'workday' | 'weekend') {
  const days =
    preset === 'all'
      ? [1, 2, 3, 4, 5, 6, 7]
      : preset === 'workday'
        ? [1, 2, 3, 4, 5]
        : [6, 7]
  updateCustomAvoid(idx, { daysOfWeek: days })
}

// ---------- 排程习惯区（与「权限控制 → 用户信息库」双向同步） ----------

const localProfileEnabled = ref(false)
const localHabits = ref<UserProfileEntry[]>([])
const habitDirty = ref(false)

function syncHabitsFromProps() {
  const pv = props.profileView
  localProfileEnabled.value = Boolean(pv?.enabled)
  localHabits.value = (pv?.entries ?? [])
    .filter((e) => e.category === 'SCHEDULE_HABIT')
    .map((e) => ({ ...e }))
  habitDirty.value = false
}

watch(
  () => props.profileView,
  () => syncHabitsFromProps(),
  { immediate: true, deep: true },
)

const totalFeedbackCount = computed(() => props.habitOverview?.stats.totalFeedbackCount ?? 0)
const avoidedSummary = computed(() =>
  (props.habitOverview?.stats.avoidedWindows ?? []).slice(0, 2).map((w) => w.range),
)
const preferredSummary = computed(() =>
  (props.habitOverview?.stats.preferredWindows ?? []).slice(0, 2).map((w) => w.range),
)
const avgLeadText = computed(() => {
  const h = props.habitOverview?.stats.avgDeadlineLeadHours
  if (h === null || h === undefined) return ''
  if (h >= 24) return `提前 ${(h / 24).toFixed(1)} 天完成`
  return `提前 ${h.toFixed(1)} 小时完成`
})

function addManualHabit() {
  localHabits.value.push({
    id: `habit-${Date.now()}-${Math.random().toString(36).slice(2, 6)}`,
    category: 'SCHEDULE_HABIT',
    content: '',
    updatedAt: null,
    source: 'MANUAL',
    locked: true,
  })
  if (props.llmReady && !localProfileEnabled.value) {
    localProfileEnabled.value = true
  }
  habitDirty.value = true
}

function toggleHabitLock(idx: number) {
  const item = localHabits.value[idx]
  if (!item) return
  item.locked = !item.locked
  habitDirty.value = true
}

function onHabitTextInput(idx: number, val: string) {
  const item = localHabits.value[idx]
  if (!item) return
  item.content = val
  if (item.source === 'AI_LEARNED') {
    item.locked = true
  }
  habitDirty.value = true
}

function removeHabit(idx: number) {
  localHabits.value.splice(idx, 1)
  habitDirty.value = true
}

function onProfileEnabledChange(val: boolean) {
  localProfileEnabled.value = val
  habitDirty.value = true
}

function submitHabits() {
  const cleaned = localHabits.value
    .map((e) => ({ ...e, content: e.content.trim() }))
    .filter((e) => e.content.length > 0)
  emit('saveHabits', {
    enabled: localProfileEnabled.value,
    habitEntries: cleaned,
  })
}
</script>

<template>
  <aside class="rules-col" aria-label="我的排程设定">
    <!-- 卡片 1：显性排程设定（单一配置源，0 Token 独立生效） -->
    <section v-loading="loading" class="rule-card">
      <header class="rule-card__head">
        <div>
          <div class="rule-card__title-row">
            <h2 class="rule-card__title">我的排程设定</h2>
            <span v-if="dirty" class="rule-pill rule-pill--warn">未保存</span>
            <span v-else-if="customized" class="rule-pill rule-pill--pine">已自定义</span>
            <span v-else class="rule-pill">系统默认</span>
          </div>
        </div>
      </header>

      <div class="rule-card__body">
        <!-- 分组 1：作息时间窗 -->
        <div class="rule-sec">
          <div class="rule-sec__head">
            <span class="rule-sec__title">可排作息时间窗</span>
          </div>
          <div class="time-pair-row">
            <label class="time-pair-label">每日</label>
            <input
              type="time"
              class="rule-time mono"
              :value="modelValue.activeStart"
              aria-label="每日开始时间"
              @input="patchPref({ activeStart: ($event.target as HTMLInputElement).value })"
            />
            <span class="time-tilde">–</span>
            <input
              type="time"
              class="rule-time mono"
              :value="modelValue.activeEnd"
              aria-label="每日结束时间"
              @input="patchPref({ activeEnd: ($event.target as HTMLInputElement).value })"
            />
          </div>

          <div class="switch-row">
            <label class="switch-label">
              <span>周末使用独立作息</span>
            </label>
            <el-switch
              size="small"
              :model-value="modelValue.weekendCustomEnabled"
              @update:model-value="(v) => patchPref({ weekendCustomEnabled: Boolean(v) })"
            />
          </div>
          <div v-if="modelValue.weekendCustomEnabled" class="time-pair-row time-pair-row--indent">
            <label class="time-pair-label">周末</label>
            <input
              type="time"
              class="rule-time mono"
              :value="modelValue.weekendActiveStart"
              aria-label="周末开始时间"
              @input="patchPref({ weekendActiveStart: ($event.target as HTMLInputElement).value })"
            />
            <span class="time-tilde">–</span>
            <input
              type="time"
              class="rule-time mono"
              :value="modelValue.weekendActiveEnd"
              aria-label="周末结束时间"
              @input="patchPref({ weekendActiveEnd: ($event.target as HTMLInputElement).value })"
            />
          </div>
        </div>

        <!-- 分组 2：避让时段（午休 / 晚饭 / 自定义） -->
        <div class="rule-sec">
          <div class="rule-sec__head">
            <span class="rule-sec__title">避让时段</span>
          </div>

          <div class="avoid-line">
            <el-switch
              size="small"
              :model-value="modelValue.avoidLunch"
              @update:model-value="(v) => patchPref({ avoidLunch: Boolean(v) })"
            />
            <span class="avoid-line__name">午休</span>
            <input
              type="time"
              class="rule-time mono"
              :disabled="!modelValue.avoidLunch"
              :value="modelValue.lunchStart"
              @input="patchPref({ lunchStart: ($event.target as HTMLInputElement).value })"
            />
            <span class="time-tilde">–</span>
            <input
              type="time"
              class="rule-time mono"
              :disabled="!modelValue.avoidLunch"
              :value="modelValue.lunchEnd"
              @input="patchPref({ lunchEnd: ($event.target as HTMLInputElement).value })"
            />
          </div>

          <div class="avoid-line">
            <el-switch
              size="small"
              :model-value="modelValue.avoidDinner"
              @update:model-value="(v) => patchPref({ avoidDinner: Boolean(v) })"
            />
            <span class="avoid-line__name">晚饭</span>
            <input
              type="time"
              class="rule-time mono"
              :disabled="!modelValue.avoidDinner"
              :value="modelValue.dinnerStart"
              @input="patchPref({ dinnerStart: ($event.target as HTMLInputElement).value })"
            />
            <span class="time-tilde">–</span>
            <input
              type="time"
              class="rule-time mono"
              :disabled="!modelValue.avoidDinner"
              :value="modelValue.dinnerEnd"
              @input="patchPref({ dinnerEnd: ($event.target as HTMLInputElement).value })"
            />
          </div>

          <!-- 自定义避让段列表 -->
          <div v-if="modelValue.customAvoidPeriods.length > 0" class="custom-avoid-list">
            <div
              v-for="(item, idx) in modelValue.customAvoidPeriods"
              :key="item.id"
              class="custom-avoid-item"
              :class="{ 'is-disabled': !item.enabled }"
            >
              <div class="custom-avoid-item__top">
                <el-switch
                  size="small"
                  :model-value="item.enabled"
                  @update:model-value="(v) => updateCustomAvoid(idx, { enabled: Boolean(v) })"
                />
                <input
                  type="text"
                  class="rule-text"
                  maxlength="24"
                  placeholder="如：健身 / 晚自习"
                  :value="item.label"
                  @input="updateCustomAvoid(idx, { label: ($event.target as HTMLInputElement).value })"
                />
                <button
                  type="button"
                  class="icon-del-btn"
                  title="删除该避让时段"
                  aria-label="删除该避让时段"
                  @click="removeCustomAvoid(idx)"
                >
                  ×
                </button>
              </div>
              <div class="custom-avoid-item__mid">
                <input
                  type="time"
                  class="rule-time mono"
                  :value="item.start"
                  @input="updateCustomAvoid(idx, { start: ($event.target as HTMLInputElement).value })"
                />
                <span class="time-tilde">–</span>
                <input
                  type="time"
                  class="rule-time mono"
                  :value="item.end"
                  @input="updateCustomAvoid(idx, { end: ($event.target as HTMLInputElement).value })"
                />
                <div class="preset-links">
                  <button type="button" class="preset-btn" @click="setCustomAvoidDaysPreset(idx, 'all')">每日</button>
                  <button type="button" class="preset-btn" @click="setCustomAvoidDaysPreset(idx, 'workday')">工作日</button>
                  <button type="button" class="preset-btn" @click="setCustomAvoidDaysPreset(idx, 'weekend')">周末</button>
                </div>
              </div>
              <div class="wday-chips">
                <button
                  v-for="w in WEEKDAYS"
                  :key="w.num"
                  type="button"
                  class="wday-chip"
                  :class="{ 'is-on': item.daysOfWeek.includes(w.num) }"
                  @click="toggleCustomAvoidDay(idx, w.num)"
                >
                  {{ w.label }}
                </button>
              </div>
            </div>
          </div>

          <button
            type="button"
            class="add-dashed-btn"
            :disabled="modelValue.customAvoidPeriods.length >= 10"
            @click="addCustomAvoid"
          >
            + 添加自定义避让时段
            <span v-if="modelValue.customAvoidPeriods.length > 0" class="mono">
              ({{ modelValue.customAvoidPeriods.length }}/10)
            </span>
          </button>
        </div>

        <!-- 分组 3：顺路与缓冲间隙 -->
        <div class="rule-sec">
          <div class="rule-sec__head">
            <span class="rule-sec__title">顺路打包与缓冲间隙</span>
          </div>
          <div class="switch-row">
            <label class="switch-label">
              <span>同地点任务优先顺路打包</span>
            </label>
            <el-switch
              size="small"
              :model-value="modelValue.preferSamePlaceClustering"
              @update:model-value="(v) => patchPref({ preferSamePlaceClustering: Boolean(v) })"
            />
          </div>
          <div class="num-grid-2">
            <div class="num-field">
              <span class="num-field__label">跨地点缓冲</span>
              <div class="num-field__ctrl">
                <el-input-number
                  size="small"
                  :model-value="modelValue.interBlockBufferMinutes"
                  :min="0"
                  :max="60"
                  :step="5"
                  controls-position="right"
                  @update:model-value="(v) => patchPref({ interBlockBufferMinutes: Number(v ?? 15) })"
                />
                <span class="num-unit">分</span>
              </div>
            </div>
            <div class="num-field">
              <span class="num-field__label">同地点衔接</span>
              <div class="num-field__ctrl">
                <el-input-number
                  size="small"
                  :model-value="modelValue.samePlaceBufferMinutes"
                  :min="0"
                  :max="30"
                  :step="5"
                  controls-position="right"
                  @update:model-value="(v) => patchPref({ samePlaceBufferMinutes: Number(v ?? 5) })"
                />
                <span class="num-unit">分</span>
              </div>
            </div>
          </div>
        </div>

        <!-- 分组 4：DDL 提前分散 -->
        <div class="rule-sec">
          <div class="rule-sec__head">
            <span class="rule-sec__title">DDL 提前量与分散</span>
          </div>
          <div class="num-grid-2">
            <div class="num-field">
              <span class="num-field__label">优先提前（起）</span>
              <div class="num-field__ctrl">
                <el-input-number
                  size="small"
                  :model-value="modelValue.ddlLeadDaysMin"
                  :min="0"
                  :max="7"
                  controls-position="right"
                  @update:model-value="
                    (v) => {
                      const min = Number(v ?? 1)
                      patchPref({
                        ddlLeadDaysMin: min,
                        ddlLeadDaysMax: Math.max(min, modelValue.ddlLeadDaysMax),
                      })
                    }
                  "
                />
                <span class="num-unit">天</span>
              </div>
            </div>
            <div class="num-field">
              <span class="num-field__label">优先提前（止）</span>
              <div class="num-field__ctrl">
                <el-input-number
                  size="small"
                  :model-value="modelValue.ddlLeadDaysMax"
                  :min="modelValue.ddlLeadDaysMin"
                  :max="14"
                  controls-position="right"
                  @update:model-value="(v) => patchPref({ ddlLeadDaysMax: Number(v ?? 2) })"
                />
                <span class="num-unit">天</span>
              </div>
            </div>
          </div>
          <div class="inline-num-row">
            <span class="num-field__label">截止前安全余量</span>
            <div class="num-field__ctrl">
              <el-input-number
                size="small"
                :model-value="modelValue.ddlSafetyBufferMinutes"
                :min="0"
                :max="240"
                :step="15"
                controls-position="right"
                @update:model-value="(v) => patchPref({ ddlSafetyBufferMinutes: Number(v ?? 30) })"
              />
              <span class="num-unit">分钟</span>
            </div>
          </div>
        </div>

        <!-- 高级规则（默认折叠） -->
        <div class="adv-wrap">
          <button
            type="button"
            class="adv-toggle"
            :aria-expanded="advancedOpen"
            @click="advancedOpen = !advancedOpen"
          >
            <span>高级规则</span>
            <span class="adv-toggle__right">
              <span class="adv-toggle__meta">负荷上限 · 分类耗时 · 护栏边界</span>
              <span class="chev" :class="{ 'is-open': advancedOpen }">▾</span>
            </span>
          </button>

          <div v-if="advancedOpen" class="adv-body">
            <!-- 单日弹性负荷上限 -->
            <div class="switch-row">
              <label class="switch-label">
                <span>限制单日弹性任务总时长</span>
              </label>
              <el-switch v-model="dailyCapEnabled" size="small" />
            </div>
            <div v-if="dailyCapEnabled" class="inline-num-row">
              <span class="num-field__label">单日弹性上限</span>
              <div class="num-field__ctrl">
                <el-input-number
                  size="small"
                  :model-value="modelValue.maxDailyElasticMinutes"
                  :min="30"
                  :max="720"
                  :step="30"
                  controls-position="right"
                  @update:model-value="(v) => patchPref({ maxDailyElasticMinutes: Number(v ?? 180) })"
                />
                <span class="num-unit">分钟</span>
              </div>
            </div>

            <!-- 各类任务默认耗时 -->
            <div class="sub-block">
              <div class="sub-block__label">各类任务默认估算时长（分钟）</div>
              <div class="dur-grid">
                <div v-for="t in TASK_TYPE_LABELS" :key="t.key" class="dur-cell">
                  <span class="dur-cell__name">{{ t.label }}</span>
                  <el-input-number
                    size="small"
                    :model-value="modelValue.taskDurationsMin[t.key] ?? 30"
                    :min="5"
                    :max="240"
                    :step="5"
                    controls-position="right"
                    @update:model-value="(v) => updateTaskDuration(t.key, Number(v ?? 30))"
                  />
                </div>
              </div>
            </div>

            <!-- 远期 DDL 阈值 & 浮动分散天数 -->
            <div class="num-grid-2">
              <div class="num-field">
                <span class="num-field__label">远期 DDL 阈值</span>
                <div class="num-field__ctrl">
                  <el-input-number
                    size="small"
                    :model-value="modelValue.farDdlThresholdHours"
                    :min="12"
                    :max="168"
                    :step="12"
                    controls-position="right"
                    @update:model-value="(v) => patchPref({ farDdlThresholdHours: Number(v ?? 48) })"
                  />
                  <span class="num-unit">时</span>
                </div>
              </div>
              <div class="num-field">
                <span class="num-field__label">无 DDL 分散天数</span>
                <div class="num-field__ctrl">
                  <el-input-number
                    size="small"
                    :model-value="modelValue.floatingSpreadDays"
                    :min="1"
                    :max="7"
                    controls-position="right"
                    @update:model-value="(v) => patchPref({ floatingSpreadDays: Number(v ?? 3) })"
                  />
                  <span class="num-unit">天</span>
                </div>
              </div>
            </div>

            <!-- 对齐步长与单块时长边界 -->
            <div class="inline-num-row">
              <span class="num-field__label">起止时间对齐刻度</span>
              <div class="seg-mini">
                <button
                  type="button"
                  class="seg-mini__btn"
                  :class="{ 'is-on': modelValue.slotAlignMinutes === 15 }"
                  @click="patchPref({ slotAlignMinutes: 15 })"
                >
                  15 分钟
                </button>
                <button
                  type="button"
                  class="seg-mini__btn"
                  :class="{ 'is-on': modelValue.slotAlignMinutes === 5 }"
                  @click="patchPref({ slotAlignMinutes: 5 })"
                >
                  5 分钟
                </button>
              </div>
            </div>

            <div class="num-grid-2">
              <div class="num-field">
                <span class="num-field__label">单块最短时长</span>
                <div class="num-field__ctrl">
                  <el-input-number
                    size="small"
                    :model-value="modelValue.minBlockMinutes"
                    :min="5"
                    :max="60"
                    :step="5"
                    controls-position="right"
                    @update:model-value="(v) => patchPref({ minBlockMinutes: Number(v ?? 10) })"
                  />
                  <span class="num-unit">分</span>
                </div>
              </div>
              <div class="num-field">
                <span class="num-field__label">单块最长时长</span>
                <div class="num-field__ctrl">
                  <el-input-number
                    size="small"
                    :model-value="modelValue.maxBlockMinutes"
                    :min="30"
                    :max="360"
                    :step="15"
                    controls-position="right"
                    @update:model-value="(v) => patchPref({ maxBlockMinutes: Number(v ?? 180) })"
                  />
                  <span class="num-unit">分</span>
                </div>
              </div>
            </div>

            <div class="inline-num-row">
              <span class="num-field__label">紧张时段保底缓冲</span>
              <div class="num-field__ctrl">
                <el-input-number
                  size="small"
                  :model-value="modelValue.minFallbackBufferMinutes"
                  :min="0"
                  :max="30"
                  :step="5"
                  controls-position="right"
                  @update:model-value="(v) => patchPref({ minFallbackBufferMinutes: Number(v ?? 5) })"
                />
                <span class="num-unit">分钟</span>
              </div>
            </div>

            <div class="switch-row">
              <label class="switch-label">
                <span>显式窄窗口允许落入避让段</span>
                <span class="switch-sub">如“12:15 食堂取餐”恰好在午休段内时仍允许排入</span>
              </label>
              <el-switch
                size="small"
                :model-value="modelValue.allowExplicitWindowOverride"
                @update:model-value="(v) => patchPref({ allowExplicitWindowOverride: Boolean(v) })"
              />
            </div>

            <div class="switch-row">
              <label class="switch-label">
                <span>AI 排程同样严格遵守避让时段</span>
                <span class="switch-sub">开启后 AI 与规则共享同一空闲切片和硬校验护栏</span>
              </label>
              <el-switch
                size="small"
                :model-value="modelValue.strictAvoidInAi"
                @update:model-value="(v) => patchPref({ strictAvoidInAi: Boolean(v) })"
              />
            </div>
          </div>
        </div>
      </div>

      <footer class="rule-card__foot">
        <el-button
          size="small"
          :loading="resetting"
          :disabled="!customized && !dirty"
          @click="emit('reset')"
        >
          恢复默认
        </el-button>
        <el-button
          size="small"
          type="primary"
          :loading="saving"
          :disabled="!dirty"
          @click="emit('save')"
        >
          保存设定
        </el-button>
      </footer>
    </section>

    <!-- 卡片 2：AI 排程习惯与 0-Token 行为统计（未配置大模型时默认折叠，轻量不打扰） -->
    <section class="rule-card rule-card--habits">
      <button
        type="button"
        class="habit-head-btn"
        :aria-expanded="habitsOpen"
        @click="habitsOpen = !habitsOpen"
      >
        <div class="habit-head-btn__left">
          <span class="rule-card__title">
            {{ llmReady ? '✨ AI 排程习惯' : '排程行为统计' }}
          </span>
          <span v-if="totalFeedbackCount > 0" class="rule-pill mono">
            {{ totalFeedbackCount }} 次改期统计
          </span>
          <span v-else-if="!llmReady" class="rule-pill">0 Token</span>
        </div>
        <span class="chev" :class="{ 'is-open': habitsOpen }">▾</span>
      </button>

      <div v-if="habitsOpen" class="habit-body">
        <!-- 0-Token 统计摘要（有记录时展示） -->
        <div v-if="totalFeedbackCount > 0" class="stat-chips">
          <span v-for="w in avoidedSummary" :key="`av-${w}`" class="stat-chip stat-chip--avoid">
            常避开 {{ w }}
          </span>
          <span v-for="w in preferredSummary" :key="`pf-${w}`" class="stat-chip stat-chip--pref">
            常选 {{ w }}
          </span>
          <span v-if="avgLeadText" class="stat-chip">
            {{ avgLeadText }}
          </span>
        </div>

        <!-- 未配置大模型：仅轻量引导，不拦截规则排程 -->
        <div v-if="!llmReady" class="habit-no-llm">
          <span v-if="totalFeedbackCount === 0">暂无改期统计。</span>
          <RouterLink to="/consent" class="habit-link">前往配置大模型 →</RouterLink>
        </div>

        <!-- 已配置大模型：展示与「权限控制 → 用户信息库」双向同步的排程习惯 -->
        <template v-else>
          <div class="habit-toolbar">
            <label class="habit-enable">
              <el-switch
                size="small"
                :model-value="localProfileEnabled"
                @update:model-value="(v) => onProfileEnabledChange(Boolean(v))"
              />
              <span>排程时参考已学习习惯</span>
            </label>
            <el-button
              size="small"
              :loading="habitRefreshing"
              @click="emit('refreshHabits')"
            >
              ✨ 刷新习惯
            </el-button>
          </div>

          <div v-if="localHabits.length === 0" class="habit-empty">
            暂无已提炼的排程习惯，点击「刷新习惯」或手动添加一条。
          </div>

          <ul v-else class="habit-list">
            <li v-for="(item, idx) in localHabits" :key="item.id" class="habit-item">
              <div class="habit-item__top">
                <span
                  class="habit-badge"
                  :class="item.source === 'AI_LEARNED' ? 'habit-badge--ai' : 'habit-badge--manual'"
                >
                  {{ item.source === 'AI_LEARNED' ? 'AI 自动学习' : '手动添加' }}
                </span>
                <div class="habit-item__ops">
                  <button
                    type="button"
                    class="mini-op-btn"
                    :class="{ 'is-locked': item.locked }"
                    :title="item.locked ? '已锁定：AI 刷新时不会改写此条' : '点击锁定，防止 AI 刷新覆盖'"
                    @click="toggleHabitLock(idx)"
                  >
                    {{ item.locked ? '🔒 已锁定' : '🔓 锁定' }}
                  </button>
                  <button
                    type="button"
                    class="mini-op-btn mini-op-btn--del"
                    @click="removeHabit(idx)"
                  >
                    删除
                  </button>
                </div>
              </div>
              <input
                type="text"
                class="habit-input"
                maxlength="120"
                placeholder="输入习惯描述，如：晚饭后半小时内不排新任务"
                :value="item.content"
                @input="onHabitTextInput(idx, ($event.target as HTMLInputElement).value)"
              />
            </li>
          </ul>

          <div class="habit-foot">
            <button type="button" class="add-dashed-btn add-dashed-btn--sm" @click="addManualHabit">
              + 手动添加习惯
            </button>
            <el-button
              v-if="habitDirty"
              size="small"
              type="primary"
              :loading="habitSaving"
              @click="submitHabits"
            >
              保存习惯
            </el-button>
          </div>

          <div class="habit-sync-note">
            <RouterLink to="/consent" class="habit-link">查看全部 →</RouterLink>
          </div>
        </template>
      </div>
    </section>
  </aside>
</template>

<style scoped>
.rules-col {
  display: flex;
  flex-direction: column;
  gap: 14px;
  min-width: 0;
}

.rule-card {
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  border-radius: var(--radius-card, 16px);
  box-shadow: var(--shadow-card, 0 2px 12px rgba(15, 35, 30, 0.04));
  overflow: hidden;
}

.rule-card__head {
  padding: 16px 18px 12px;
  border-bottom: 1px solid var(--line, #e6ecea);
}

.rule-card__title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.rule-card__title {
  margin: 0;
  font-size: 15px;
  font-weight: 700;
  color: var(--ink, #1e293b);
}

.rule-card__sub {
  margin: 4px 0 0;
  font-size: 12px;
  color: var(--muted, #64748b);
}

.rule-pill {
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  color: var(--muted, #64748b);
  font-size: 11px;
  font-weight: 600;
}

.rule-pill--pine {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
}

.rule-pill--warn {
  background: #fffbeb;
  border-color: #f2d590;
  color: #b45309;
}

.rule-card__body {
  padding: 14px 18px;
  display: flex;
  flex-direction: column;
  gap: 16px;
}

.rule-sec {
  display: flex;
  flex-direction: column;
  gap: 9px;
  padding-bottom: 14px;
  border-bottom: 1px solid var(--line, #e6ecea);
}

.rule-sec__head {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.rule-sec__title {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.rule-sec__hint {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.time-pair-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.time-pair-row--indent {
  padding-left: 10px;
  border-left: 2px solid var(--pine-border, #cbe5dc);
}

.time-pair-label {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink-soft, #475569);
  min-width: 30px;
}

.rule-time {
  height: 30px;
  padding: 0 8px;
  border: 1px solid var(--line-strong, #d5dfdc);
  border-radius: 8px;
  background: var(--paper, #ffffff);
  color: var(--ink, #1e293b);
  font-size: 12.5px;
}

.rule-time:disabled {
  background: var(--surface, #f8fafb);
  color: var(--subtle, #94a3b8);
}

.time-tilde {
  color: var(--muted, #64748b);
  font-size: 12px;
}

.switch-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
}

.switch-label {
  display: flex;
  flex-direction: column;
  gap: 1px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink, #1e293b);
}

.switch-sub {
  font-size: 11px;
  font-weight: 400;
  color: var(--muted, #64748b);
}

.avoid-line {
  display: flex;
  align-items: center;
  gap: 8px;
}

.avoid-line__name {
  min-width: 32px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink, #1e293b);
}

.custom-avoid-list {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.custom-avoid-item {
  display: flex;
  flex-direction: column;
  gap: 7px;
  padding: 9px 10px;
  border-radius: 10px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
}

.custom-avoid-item.is-disabled {
  opacity: 0.65;
}

.custom-avoid-item__top {
  display: flex;
  align-items: center;
  gap: 8px;
}

.rule-text {
  flex: 1;
  min-width: 0;
  height: 28px;
  padding: 0 8px;
  border: 1px solid var(--line-strong, #d5dfdc);
  border-radius: 7px;
  background: var(--paper, #ffffff);
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 12.5px;
}

.icon-del-btn {
  width: 24px;
  height: 24px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--muted, #64748b);
  font-size: 16px;
  line-height: 1;
  cursor: pointer;
}

.icon-del-btn:hover {
  background: #fee2e2;
  color: #dc2626;
}

.custom-avoid-item__mid {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.preset-links {
  margin-left: auto;
  display: inline-flex;
  gap: 4px;
}

.preset-btn {
  padding: 2px 6px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 6px;
  background: var(--paper, #ffffff);
  color: var(--muted, #64748b);
  font-family: inherit;
  font-size: 11px;
  cursor: pointer;
}

.preset-btn:hover {
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
}

.wday-chips {
  display: flex;
  gap: 4px;
}

.wday-chip {
  flex: 1;
  height: 24px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 6px;
  background: var(--paper, #ffffff);
  color: var(--muted, #64748b);
  font-family: inherit;
  font-size: 11px;
  font-weight: 500;
  cursor: pointer;
}

.wday-chip.is-on {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
}

.add-dashed-btn {
  width: 100%;
  padding: 7px 10px;
  border: 1px dashed var(--line-strong, #d5dfdc);
  border-radius: 9px;
  background: transparent;
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
  transition: background-color 140ms ease, border-color 140ms ease;
}

.add-dashed-btn:hover:not(:disabled) {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine, #1b6b5a);
}

.add-dashed-btn:disabled {
  opacity: 0.5;
  cursor: not-allowed;
}

.add-dashed-btn--sm {
  width: auto;
  padding: 5px 10px;
}

.num-grid-2 {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.num-field {
  display: flex;
  flex-direction: column;
  gap: 5px;
}

.num-field__label {
  font-size: 12px;
  color: var(--ink-soft, #475569);
}

.num-field__ctrl {
  display: inline-flex;
  align-items: center;
  gap: 5px;
}

.num-field__ctrl :deep(.el-input-number) {
  width: 88px;
}

.num-unit {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.inline-num-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.adv-wrap {
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.adv-toggle {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: 8px 10px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 10px;
  background: var(--surface, #f8fafb);
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.adv-toggle:hover {
  border-color: var(--pine-border, #cbe5dc);
}

.adv-toggle__right {
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.adv-toggle__meta {
  font-size: 11px;
  font-weight: 400;
  color: var(--muted, #64748b);
}

.chev {
  display: inline-block;
  font-size: 12px;
  color: var(--muted, #64748b);
  transition: transform 150ms ease;
}

.chev.is-open {
  transform: rotate(180deg);
}

.adv-body {
  display: flex;
  flex-direction: column;
  gap: 12px;
  padding: 12px;
  border-radius: 10px;
  border: 1px solid var(--line, #e6ecea);
  background: #fafcfb;
}

.sub-block {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.sub-block__label {
  font-size: 12px;
  font-weight: 500;
  color: var(--ink-soft, #475569);
}

.dur-grid {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 7px 10px;
}

.dur-cell {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.dur-cell__name {
  font-size: 12px;
  color: var(--ink, #1e293b);
}

.dur-cell :deep(.el-input-number) {
  width: 82px;
}

.seg-mini {
  display: inline-flex;
  padding: 2px;
  background: #e9efed;
  border-radius: 8px;
  gap: 2px;
}

.seg-mini__btn {
  padding: 3px 9px;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11.5px;
  cursor: pointer;
}

.seg-mini__btn.is-on {
  background: var(--paper, #ffffff);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  box-shadow: 0 1px 2px rgba(15, 35, 30, 0.08);
}

.rule-card__foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 12px 18px;
  border-top: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
}

/* 习惯卡片 */
.habit-head-btn {
  display: flex;
  align-items: center;
  justify-content: space-between;
  width: 100%;
  padding: 14px 18px;
  border: 0;
  background: transparent;
  font-family: inherit;
  cursor: pointer;
  text-align: left;
}

.habit-head-btn:hover {
  background: var(--surface, #f8fafb);
}

.habit-head-btn__left {
  display: flex;
  align-items: center;
  gap: 8px;
}

.habit-body {
  padding: 0 18px 16px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  border-top: 1px solid var(--line, #e6ecea);
  padding-top: 12px;
}

.stat-chips {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.stat-chip {
  padding: 2px 8px;
  border-radius: 999px;
  font-size: 11.5px;
  font-weight: 500;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  color: var(--ink-soft, #475569);
}

.stat-chip--avoid {
  background: #fffbeb;
  border-color: #f2d590;
  color: #92400e;
}

.stat-chip--pref {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
}

.habit-muted,
.habit-empty {
  margin: 0;
  font-size: 12px;
  line-height: 1.5;
  color: var(--muted, #64748b);
}

.habit-no-llm {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 9px 11px;
  border-radius: 10px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  font-size: 12px;
  color: var(--muted, #64748b);
}

.habit-link {
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  text-decoration: none;
}

.habit-link:hover {
  text-decoration: underline;
}

.habit-toolbar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.habit-enable {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  font-size: 12.5px;
  font-weight: 500;
  color: var(--ink, #1e293b);
}

.habit-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.habit-item {
  display: flex;
  flex-direction: column;
  gap: 6px;
  padding: 8px 10px;
  border-radius: 10px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
}

.habit-item__top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.habit-badge {
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 10.5px;
  font-weight: 600;
}

.habit-badge--ai {
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
}

.habit-badge--manual {
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  color: var(--muted, #64748b);
}

.habit-item__ops {
  display: inline-flex;
  gap: 6px;
}

.mini-op-btn {
  padding: 1px 6px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 6px;
  background: var(--paper, #ffffff);
  color: var(--muted, #64748b);
  font-family: inherit;
  font-size: 11px;
  cursor: pointer;
}

.mini-op-btn.is-locked {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
}

.mini-op-btn--del:hover {
  border-color: #fecaca;
  color: #dc2626;
}

.habit-input {
  width: 100%;
  height: 30px;
  padding: 0 9px;
  border: 1px solid var(--line-strong, #d5dfdc);
  border-radius: 7px;
  background: var(--paper, #ffffff);
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 12.5px;
}

.habit-foot {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.habit-sync-note {
  display: flex;
  align-items: center;
  justify-content: flex-end;
  font-size: 11.5px;
  color: var(--muted, #64748b);
  padding-top: 6px;
  border-top: 1px dashed var(--line, #e6ecea);
}
</style>
