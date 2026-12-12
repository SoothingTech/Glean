<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref } from 'vue'
import type { ReminderItem } from '@/api/reminders'
import { copyToClipboard } from '@/utils/format'
import {
  describeReminderSemantics,
  extractScheduleKeyFields,
  getCategoryPalette,
  type ReminderSemanticInfo,
  type ScheduleKeyField,
} from '@/utils/scheduleMeta'

const props = defineProps<{
  visible: boolean
  reminders: ReminderItem[]
  loading: boolean
  busyId: string | null
  ackAllBusy: boolean
  nowMs: number
  /** 日视图已占右侧双栏时强制走滑出抽屉，避免挤压工作台 */
  forceDrawer?: boolean
}>()

const emit = defineEmits<{
  close: []
  refresh: []
  locate: [item: ReminderItem]
  snooze: [item: ReminderItem, minutes: 10 | 30]
  complete: [item: ReminderItem]
  ack: [item: ReminderItem]
  ackAll: []
}>()

const viewportWidth = ref(typeof window === 'undefined' ? 1440 : window.innerWidth)
const useInlinePanel = computed(() => !props.forceDrawer && viewportWidth.value >= 1280)

function onResize() {
  viewportWidth.value = window.innerWidth
}

onMounted(() => {
  window.addEventListener('resize', onResize)
})

onBeforeUnmount(() => {
  window.removeEventListener('resize', onResize)
})

interface EnrichedReminderRow {
  item: ReminderItem
  title: string
  palette: ReturnType<typeof getCategoryPalette>
  semantic: ReminderSemanticInfo
  badges: ScheduleKeyField[]
}

const rows = computed<EnrichedReminderRow[]>(() =>
  props.reminders.map((item) => {
    const palette = getCategoryPalette(item.taskType, item.taskTypeLabel)
    const semantic = describeReminderSemantics(item, props.nowMs)
    const badges = extractScheduleKeyFields(item.sourceSnippet, item.place).slice(0, 2)
    return {
      item,
      title: item.taskTitle?.trim() || '关联日程提醒',
      palette,
      semantic,
      badges,
    }
  }),
)

function onSnoozeCommand(item: ReminderItem, command: string | number | object) {
  const mins = Number(command) === 30 ? 30 : 10
  emit('snooze', item, mins)
}

function handleLocate(item: ReminderItem) {
  emit('locate', item)
  if (!useInlinePanel.value) {
    emit('close')
  }
}
</script>

<template>
  <!-- 宽屏且非日视图（>=1280px）：右侧内联可折叠面板 -->
  <aside
    v-if="visible && useInlinePanel"
    class="rem-panel"
    aria-label="提醒面板"
  >
    <header class="rem-panel__head">
      <div class="rem-panel__title-wrap">
        <h2 class="rem-panel__title">提醒</h2>
        <span class="rem-panel__count mono">{{ reminders.length }} 条待确认</span>
      </div>
      <div class="rem-panel__head-actions">
        <button
          v-if="reminders.length > 0"
          type="button"
          class="rem-link-btn"
          :disabled="ackAllBusy"
          @click="emit('ackAll')"
        >
          {{ ackAllBusy ? '处理中…' : '全部已读' }}
        </button>
        <el-tooltip content="刷新提醒" placement="bottom" :show-after="250">
          <button
            type="button"
            class="rem-icon-btn"
            aria-label="刷新提醒"
            :disabled="loading"
            @click="emit('refresh')"
          >
            <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
              <path d="M16.5 10a6.5 6.5 0 1 1-1.6-4.27" />
              <path d="M16.5 3.5v3.2h-3.2" />
            </svg>
          </button>
        </el-tooltip>
        <button
          type="button"
          class="rem-icon-btn"
          aria-label="收起提醒面板"
          title="收起"
          @click="emit('close')"
        >
          ×
        </button>
      </div>
    </header>

    <div class="rem-panel__body">
      <div v-if="rows.length === 0" class="rem-empty">
        <div class="rem-empty__ico" aria-hidden="true">
          <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
            <path d="M18 8a6 6 0 1 0-12 0c0 5-2 6.5-2 6.5h16s-2-1.5-2-6.5" />
            <path d="M10.3 19.5a2 2 0 0 0 3.4 0" />
            <path d="M9.5 10.5l1.7 1.7 3.3-3.3" />
          </svg>
        </div>
        <p class="rem-empty__title">暂无待确认提醒</p>
        <p class="rem-empty__sub">日程开始前将自动提醒，点击任意提醒可快速定位到对应时间块。</p>
      </div>

      <ul v-else class="rem-list">
        <li
          v-for="row in rows"
          :key="row.item.id"
          class="rem-card"
          :class="`rem-card--${row.semantic.tone}`"
          :style="{ '--rem-cat': row.palette.bar }"
        >
          <div class="rem-card__click" role="button" tabindex="0" @click="emit('locate', row.item)" @keydown.enter.prevent="emit('locate', row.item)">
            <div class="rem-card__meta">
              <span class="rem-status" :class="`rem-status--${row.semantic.tone}`">
                <span class="rem-status__dot" />
                {{ row.semantic.statusLabel }}
              </span>
              <span class="rem-card__rel">{{ row.semantic.relativeText }}</span>
            </div>

            <div class="rem-card__title-row">
              <span class="rem-card__cat-dot" :title="row.palette.label" />
              <span class="rem-card__title">{{ row.title }}</span>
            </div>

            <div v-if="row.semantic.timeLine" class="rem-card__time mono">
              {{ row.semantic.timeLine }}
            </div>

            <div v-if="row.badges.length > 0" class="rem-card__badges">
              <button
                v-for="badge in row.badges"
                :key="`${badge.kind}-${badge.value}`"
                type="button"
                class="rem-badge"
                :class="`rem-badge--${badge.kind}`"
                :title="`点击复制${badge.label}：${badge.value}`"
                @click.stop="copyToClipboard(badge.value, `已复制${badge.label}`)"
              >
                <span class="rem-badge__k">{{ badge.label }}</span>
                <span class="rem-badge__v" :class="{ mono: badge.kind === 'code' || badge.kind === 'meeting' }">
                  {{ badge.value }}
                </span>
              </button>
            </div>
          </div>

          <div class="rem-card__actions">
            <el-dropdown trigger="click" @command="(cmd) => onSnoozeCommand(row.item, cmd)">
              <el-button
                size="small"
                class="rem-btn"
                :disabled="busyId === row.item.id"
              >
                稍后提醒 <span class="rem-btn__caret">▾</span>
              </el-button>
              <template #dropdown>
                <el-dropdown-menu>
                  <el-dropdown-item :command="10">+10 分钟后提醒</el-dropdown-item>
                  <el-dropdown-item :command="30">+30 分钟后提醒</el-dropdown-item>
                </el-dropdown-menu>
              </template>
            </el-dropdown>

            <el-button
              size="small"
              class="rem-btn"
              :loading="busyId === row.item.id"
              @click="emit('complete', row.item)"
            >
              已完成
            </el-button>

            <el-button
              size="small"
              type="primary"
              plain
              class="rem-btn rem-btn--ack"
              :loading="busyId === row.item.id"
              @click="emit('ack', row.item)"
            >
              知道了
            </el-button>
          </div>
        </li>
      </ul>
    </div>
  </aside>

  <!-- 窄屏（<1280px）或日视图双栏模式下：抽屉浮层，避免挤压主工作区 -->
  <el-drawer
    v-if="!useInlinePanel"
    :model-value="visible"
    size="368px"
    append-to-body
    :show-close="false"
    @update:model-value="(val) => !val && emit('close')"
  >
    <template #header>
      <div class="rem-drawer-head">
        <div class="rem-panel__title-wrap">
          <h2 class="rem-panel__title">提醒</h2>
          <span class="rem-panel__count mono">{{ reminders.length }} 条待确认</span>
        </div>
        <div class="rem-panel__head-actions">
          <button
            v-if="reminders.length > 0"
            type="button"
            class="rem-link-btn"
            :disabled="ackAllBusy"
            @click="emit('ackAll')"
          >
            {{ ackAllBusy ? '处理中…' : '全部已读' }}
          </button>
          <button type="button" class="rem-icon-btn" aria-label="刷新提醒" @click="emit('refresh')">
            <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
              <path d="M16.5 10a6.5 6.5 0 1 1-1.6-4.27" />
              <path d="M16.5 3.5v3.2h-3.2" />
            </svg>
          </button>
          <button type="button" class="rem-icon-btn" aria-label="关闭提醒抽屉" @click="emit('close')">
            ×
          </button>
        </div>
      </div>
    </template>

    <div v-if="rows.length === 0" class="rem-empty">
      <div class="rem-empty__ico" aria-hidden="true">
        <svg viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.6" stroke-linecap="round" stroke-linejoin="round">
          <path d="M18 8a6 6 0 1 0-12 0c0 5-2 6.5-2 6.5h16s-2-1.5-2-6.5" />
          <path d="M10.3 19.5a2 2 0 0 0 3.4 0" />
          <path d="M9.5 10.5l1.7 1.7 3.3-3.3" />
        </svg>
      </div>
      <p class="rem-empty__title">暂无待确认提醒</p>
      <p class="rem-empty__sub">日程开始前将自动提醒，点击任意提醒可快速定位到对应时间块。</p>
    </div>

    <ul v-else class="rem-list">
      <li
        v-for="row in rows"
        :key="row.item.id"
        class="rem-card"
        :class="`rem-card--${row.semantic.tone}`"
        :style="{ '--rem-cat': row.palette.bar }"
      >
        <div class="rem-card__click" role="button" tabindex="0" @click="handleLocate(row.item)">
          <div class="rem-card__meta">
            <span class="rem-status" :class="`rem-status--${row.semantic.tone}`">
              <span class="rem-status__dot" />
              {{ row.semantic.statusLabel }}
            </span>
            <span class="rem-card__rel">{{ row.semantic.relativeText }}</span>
          </div>

          <div class="rem-card__title-row">
            <span class="rem-card__cat-dot" :title="row.palette.label" />
            <span class="rem-card__title">{{ row.title }}</span>
          </div>

          <div v-if="row.semantic.timeLine" class="rem-card__time mono">
            {{ row.semantic.timeLine }}
          </div>

          <div v-if="row.badges.length > 0" class="rem-card__badges">
            <button
              v-for="badge in row.badges"
              :key="`${badge.kind}-${badge.value}`"
              type="button"
              class="rem-badge"
              :class="`rem-badge--${badge.kind}`"
              :title="`点击复制${badge.label}：${badge.value}`"
              @click.stop="copyToClipboard(badge.value, `已复制${badge.label}`)"
            >
              <span class="rem-badge__k">{{ badge.label }}</span>
              <span class="rem-badge__v" :class="{ mono: badge.kind === 'code' || badge.kind === 'meeting' }">
                {{ badge.value }}
              </span>
            </button>
          </div>
        </div>

        <div class="rem-card__actions">
          <el-dropdown trigger="click" @command="(cmd) => onSnoozeCommand(row.item, cmd)">
            <el-button size="small" class="rem-btn" :disabled="busyId === row.item.id">
              稍后提醒 <span class="rem-btn__caret">▾</span>
            </el-button>
            <template #dropdown>
              <el-dropdown-menu>
                <el-dropdown-item :command="10">+10 分钟后提醒</el-dropdown-item>
                <el-dropdown-item :command="30">+30 分钟后提醒</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>

          <el-button
            size="small"
            class="rem-btn"
            :loading="busyId === row.item.id"
            @click="emit('complete', row.item)"
          >
            已完成
          </el-button>

          <el-button
            size="small"
            type="primary"
            plain
            class="rem-btn rem-btn--ack"
            :loading="busyId === row.item.id"
            @click="emit('ack', row.item)"
          >
            知道了
          </el-button>
        </div>
      </li>
    </ul>
  </el-drawer>
</template>

<style scoped>
.rem-panel {
  width: 332px;
  flex-shrink: 0;
  display: flex;
  flex-direction: column;
  max-height: calc(100vh - 154px);
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  border-radius: var(--radius-card, 16px);
  box-shadow: var(--shadow-card, 0 2px 12px rgba(15, 35, 30, 0.04));
  overflow: hidden;
}

.rem-panel__head,
.rem-drawer-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  width: 100%;
}

.rem-panel__head {
  padding: 13px 12px 12px 15px;
  border-bottom: 1px solid var(--line, #e6ecea);
  background: #fafcfb;
}

.rem-panel__title-wrap {
  display: flex;
  align-items: baseline;
  gap: 8px;
}

.rem-panel__title {
  margin: 0;
  font-size: 15px;
  font-weight: 700;
  color: var(--ink, #1e293b);
}

.rem-panel__count {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.rem-panel__head-actions {
  display: flex;
  align-items: center;
  gap: 4px;
}

.rem-link-btn {
  padding: 3px 8px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.rem-link-btn:hover:not(:disabled) {
  background: var(--pine-soft, #edf6f3);
}

.rem-link-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.rem-icon-btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 26px;
  height: 26px;
  padding: 0;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--muted, #64748b);
  font-size: 17px;
  line-height: 1;
  cursor: pointer;
}

.rem-icon-btn svg {
  width: 14px;
  height: 14px;
}

.rem-icon-btn:hover {
  background: var(--neutral-soft, #f1f5f9);
  color: var(--ink, #1e293b);
}

.rem-panel__body {
  flex: 1;
  overflow-y: auto;
  padding: 12px;
}

.rem-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: center;
  padding: 40px 18px;
  color: var(--muted, #64748b);
}

.rem-empty__ico {
  width: 44px;
  height: 44px;
  border-radius: 14px;
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  display: flex;
  align-items: center;
  justify-content: center;
  margin-bottom: 12px;
}

.rem-empty__ico svg {
  width: 22px;
  height: 22px;
}

.rem-empty__title {
  margin: 0;
  font-size: 14px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.rem-empty__sub {
  margin: 6px 0 0;
  font-size: 12px;
  line-height: 1.6;
  color: var(--muted, #64748b);
}

.rem-list {
  list-style: none;
  margin: 0;
  padding: 0;
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.rem-card {
  border-radius: 12px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--paper, #ffffff);
  box-shadow: 0 1px 4px rgba(15, 35, 30, 0.03);
  overflow: hidden;
  transition: border-color 140ms ease, box-shadow 140ms ease;
}

.rem-card:hover {
  border-color: var(--pine-border, #cbe5dc);
  box-shadow: 0 4px 12px rgba(15, 35, 30, 0.06);
}

.rem-card--overdue {
  border-color: #f6dfc0;
}

.rem-card__click {
  padding: 11px 12px 9px;
  cursor: pointer;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.rem-card__meta {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.rem-status {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 1.5px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
}

.rem-status__dot {
  width: 5.5px;
  height: 5.5px;
  border-radius: 999px;
  background: currentColor;
}

.rem-status--soon {
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.rem-status--pending {
  background: var(--neutral-soft, #f1f5f9);
  color: var(--ink-soft, #475569);
}

.rem-status--overdue {
  background: var(--warn-soft, #fffbeb);
  color: var(--warn, #b45309);
}

.rem-card__rel {
  font-size: 11.5px;
  font-weight: 500;
  color: var(--muted, #64748b);
}

.rem-card--overdue .rem-card__rel {
  color: var(--warn, #b45309);
}

.rem-card__title-row {
  display: flex;
  align-items: flex-start;
  gap: 7px;
}

.rem-card__cat-dot {
  width: 7px;
  height: 7px;
  margin-top: 6px;
  border-radius: 999px;
  background: var(--rem-cat, #1b6b5a);
  flex-shrink: 0;
}

.rem-card__title {
  font-size: 13.5px;
  font-weight: 600;
  line-height: 1.4;
  color: var(--ink, #1e293b);
  word-break: break-word;
}

.rem-card__time {
  padding-left: 14px;
  font-size: 11.5px;
  color: var(--muted, #64748b);
  font-variant-numeric: tabular-nums;
}

.rem-card__badges {
  padding-left: 14px;
  display: flex;
  flex-wrap: wrap;
  gap: 5px;
}

.rem-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  max-width: 100%;
  padding: 2px 7px;
  border-radius: 6px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11px;
  cursor: pointer;
}

.rem-badge--code {
  background: var(--pine-soft, #edf6f3);
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine-deep, #145346);
}

.rem-badge__k {
  font-weight: 600;
  opacity: 0.85;
  flex-shrink: 0;
}

.rem-badge__v {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  font-weight: 600;
}

.rem-card__actions {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 8px 10px;
  border-top: 1px solid #f0f4f2;
  background: #fafcfb;
}

.rem-btn {
  padding: 4px 9px;
  height: 27px;
  font-size: 12px;
  border-radius: 7px;
}

.rem-btn__caret {
  margin-left: 2px;
  font-size: 10px;
  opacity: 0.75;
}

.rem-btn--ack {
  margin-left: auto;
}
</style>
