<script setup lang="ts">
import type { PeriodHeaderText, ScheduleViewMode } from '@/utils/scheduleDates'

defineProps<{
  viewMode: ScheduleViewMode
  period: PeriodHeaderText
  summaryText?: string
  loading: boolean
  busy: boolean
  exporting: boolean
  pendingReminderCount: number
  reminderOpen: boolean
  canExportIcs: boolean
}>()

const emit = defineEmits<{
  'update:viewMode': [mode: ScheduleViewMode]
  prev: []
  today: []
  next: []
  refresh: []
  replan: []
  exportPng: []
  exportPdf: []
  exportIcs: []
  toggleReminders: []
}>()

function onExportCommand(cmd: string | number | object) {
  if (cmd === 'png') emit('exportPng')
  else if (cmd === 'pdf') emit('exportPdf')
  else if (cmd === 'ics') emit('exportIcs')
}

const VIEW_MODES: Array<{ value: ScheduleViewMode; label: string }> = [
  { value: 'day', label: '日' },
  { value: 'week', label: '周' },
  { value: 'month', label: '月' },
]
</script>

<template>
  <header class="sched-bar">
    <div class="sched-bar__left">
      <div class="sched-nav" role="group" aria-label="日期导航">
        <button
          type="button"
          class="sched-nav__btn sched-nav__btn--icon"
          title="上一区间"
          aria-label="上一区间"
          @click="emit('prev')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
            <path d="M12.5 4.5L7 10l5.5 5.5" />
          </svg>
        </button>
        <button type="button" class="sched-nav__btn sched-nav__btn--today" @click="emit('today')">
          今天
        </button>
        <button
          type="button"
          class="sched-nav__btn sched-nav__btn--icon"
          title="下一区间"
          aria-label="下一区间"
          @click="emit('next')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
            <path d="M7.5 4.5L13 10l-5.5 5.5" />
          </svg>
        </button>
      </div>

      <div class="sched-period">
        <h1 class="sched-period__title">{{ period.title }}</h1>
        <span class="sched-period__range mono">{{ period.rangeHint }}</span>
        <span v-if="summaryText" class="sched-period__summary">{{ summaryText }}</span>
      </div>
    </div>

    <div class="sched-bar__right">
      <div class="sched-seg" role="tablist" aria-label="切换日程视图">
        <button
          v-for="item in VIEW_MODES"
          :key="item.value"
          type="button"
          role="tab"
          :aria-selected="viewMode === item.value"
          class="sched-seg__item"
          :class="{ 'is-active': viewMode === item.value }"
          @click="emit('update:viewMode', item.value)"
        >
          {{ item.label }}
        </button>
      </div>

      <div class="sched-bar__divider" aria-hidden="true" />

      <el-tooltip content="刷新日程" placement="bottom" :show-after="250">
        <button
          type="button"
          class="sched-icon-btn"
          :class="{ 'is-spinning': loading }"
          aria-label="刷新日程"
          :disabled="loading"
          @click="emit('refresh')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
            <path d="M16.5 10a6.5 6.5 0 1 1-1.6-4.27" />
            <path d="M16.5 3.5v3.2h-3.2" />
          </svg>
        </button>
      </el-tooltip>

      <el-tooltip
        :content="pendingReminderCount > 0 ? `${pendingReminderCount} 条待确认提醒` : '提醒'"
        placement="bottom"
        :show-after="250"
      >
        <button
          type="button"
          class="sched-icon-btn sched-bell-btn"
          :class="{ 'is-active': reminderOpen, 'has-unread': pendingReminderCount > 0 }"
          aria-label="打开或收起提醒面板"
          @click="emit('toggleReminders')"
        >
          <svg viewBox="0 0 20 20" fill="none" stroke="currentColor" stroke-width="1.75" stroke-linecap="round" stroke-linejoin="round">
            <path d="M15 7.5a5 5 0 1 0-10 0c0 4.5-2 5.75-2 5.75h14s-2-1.25-2-5.75" />
            <path d="M8.6 16.25a1.65 1.65 0 0 0 2.8 0" />
          </svg>
          <span v-if="pendingReminderCount > 0" class="sched-bell-btn__badge mono">
            {{ pendingReminderCount > 99 ? '99+' : pendingReminderCount }}
          </span>
        </button>
      </el-tooltip>

      <el-dropdown trigger="click" @command="onExportCommand">
        <el-button size="small" class="sched-action-btn" :loading="exporting">
          导出 <span class="sched-caret" aria-hidden="true">▾</span>
        </el-button>
        <template #dropdown>
          <el-dropdown-menu class="sched-export-menu">
            <el-dropdown-item command="png">
              <div class="export-opt">
                <span class="export-opt__title">导出为图片（PNG）</span>
                <span class="export-opt__desc">保存高清浅色计划卡片图</span>
              </div>
            </el-dropdown-item>
            <el-dropdown-item command="pdf">
              <div class="export-opt">
                <span class="export-opt__title">导出为 PDF</span>
                <span class="export-opt__desc">生成排版整洁的 A4 打印文档</span>
              </div>
            </el-dropdown-item>
            <el-dropdown-item v-if="canExportIcs" command="ics" divided>
              <div class="export-opt">
                <span class="export-opt__title">同步到系统日历（.ics）</span>
                <span class="export-opt__desc">导入 Apple / 手机系统日历</span>
              </div>
            </el-dropdown-item>
          </el-dropdown-menu>
        </template>
      </el-dropdown>

      <el-button
        size="small"
        type="primary"
        class="sched-action-btn sched-action-btn--primary"
        :loading="busy"
        @click="emit('replan')"
      >
        重新排程
      </el-button>
    </div>
  </header>
</template>

<style scoped>
.sched-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 12px 16px;
  margin-bottom: 14px;
}

.sched-bar__left {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 14px;
  min-width: 0;
}

.sched-nav {
  display: inline-flex;
  align-items: center;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  border-radius: 10px;
  padding: 2px;
  box-shadow: 0 1px 3px rgba(15, 35, 30, 0.03);
}

.sched-nav__btn {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  height: 28px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease;
}

.sched-nav__btn:hover {
  background: var(--surface, #f8fafb);
  color: var(--ink, #1e293b);
}

.sched-nav__btn--icon {
  width: 28px;
  padding: 0;
}

.sched-nav__btn--icon svg {
  width: 15px;
  height: 15px;
}

.sched-nav__btn--today {
  padding: 0 11px;
  border-left: 1px solid var(--line, #e6ecea);
  border-right: 1px solid var(--line, #e6ecea);
  border-radius: 0;
}

.sched-nav__btn--today:hover {
  color: var(--pine, #1b6b5a);
}

.sched-period {
  display: flex;
  align-items: baseline;
  flex-wrap: wrap;
  gap: 10px;
}

.sched-period__title {
  font-size: 20px;
  font-weight: 700;
  line-height: 1.25;
  letter-spacing: -0.01em;
  color: var(--ink, #1e293b);
}

.sched-period__range {
  font-size: 12.5px;
  font-weight: 500;
  color: var(--muted, #64748b);
  padding: 2px 8px;
  border-radius: 999px;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  font-variant-numeric: tabular-nums;
}

.sched-period__summary {
  font-size: 12px;
  font-weight: 500;
  color: var(--pine, #1b6b5a);
  padding: 2px 9px;
  border-radius: 999px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  white-space: nowrap;
}

.sched-bar__right {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
}

.sched-seg {
  display: inline-flex;
  align-items: center;
  padding: 3px;
  background: #e9efed;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 10px;
  gap: 2px;
}

.sched-seg__item {
  min-width: 40px;
  height: 26px;
  padding: 0 11px;
  border: 0;
  border-radius: 7px;
  background: transparent;
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 13px;
  font-weight: 500;
  cursor: pointer;
  transition: background-color 140ms ease, color 140ms ease, box-shadow 140ms ease;
}

.sched-seg__item:hover {
  color: var(--ink, #1e293b);
}

.sched-seg__item.is-active {
  background: var(--paper, #ffffff);
  color: var(--pine, #1b6b5a);
  font-weight: 600;
  box-shadow: 0 1px 4px rgba(15, 35, 30, 0.08);
}

.sched-bar__divider {
  width: 1px;
  height: 18px;
  background: var(--line-strong, #d5dfdc);
  margin: 0 2px;
}

.sched-icon-btn {
  position: relative;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  width: 32px;
  height: 32px;
  padding: 0;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 9px;
  background: var(--paper, #ffffff);
  color: var(--ink-soft, #475569);
  cursor: pointer;
  transition: border-color 140ms ease, color 140ms ease, background-color 140ms ease;
}

.sched-icon-btn svg {
  width: 16px;
  height: 16px;
}

.sched-icon-btn:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.sched-icon-btn:disabled {
  opacity: 0.6;
  cursor: not-allowed;
}

.sched-icon-btn.is-active {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
}

.sched-icon-btn.is-spinning svg {
  animation: schedSpin 0.8s linear infinite;
}

@keyframes schedSpin {
  from {
    transform: rotate(0deg);
  }
  to {
    transform: rotate(360deg);
  }
}

.sched-bell-btn.has-unread {
  color: var(--pine, #1b6b5a);
}

.sched-bell-btn__badge {
  position: absolute;
  top: -5px;
  right: -5px;
  min-width: 17px;
  height: 17px;
  padding: 0 4px;
  border-radius: 999px;
  background: #dc2626;
  color: #ffffff;
  font-size: 10px;
  font-weight: 700;
  line-height: 17px;
  text-align: center;
  box-shadow: 0 0 0 2px var(--canvas, #f4f6f8);
}

.sched-action-btn {
  height: 32px;
  border-radius: 9px;
  padding: 0 12px;
}

.sched-caret {
  margin-left: 3px;
  font-size: 10.5px;
  opacity: 0.72;
}

.export-opt {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding: 2px 0;
  line-height: 1.35;
}

.export-opt__title {
  font-size: 13px;
  font-weight: 500;
  color: var(--ink, #1e293b);
}

.export-opt__desc {
  font-size: 11px;
  color: var(--muted, #64748b);
}

@media (max-width: 760px) {
  .sched-period__title {
    font-size: 17px;
  }

  .sched-bar__divider {
    display: none;
  }
}
</style>
