<script setup lang="ts">
import { computed } from 'vue'

export type InboxFilter = 'all' | 'PENDING_CONFIRM' | 'CANDIDATE'

const props = defineProps<{
  filter: InboxFilter
  loading: boolean
  exporting: boolean
  canExport: boolean
  canBatch: boolean
  batchMode: boolean
  selectedCount: number
  optimizableSelectedCount: number
  allSelected: boolean
  batchLimit: number
  batchBusy: 'CONFIRM' | 'CANCEL' | 'OPTIMIZE' | null
}>()

const emit = defineEmits<{
  'update:filter': [value: InboxFilter]
  'update:batchMode': [value: boolean]
  refresh: []
  openHistory: []
  exportCsv: []
  toggleAll: []
  batchConfirm: []
  batchCancel: []
  batchAiOptimize: []
  clearSelection: []
}>()

const showBatchBar = computed(() => props.canBatch && (props.batchMode || props.selectedCount > 0))
const overLimit = computed(() => props.selectedCount > props.batchLimit)

function onFilterChange(val: string | number | boolean | undefined) {
  if (val === 'all' || val === 'PENDING_CONFIRM' || val === 'CANDIDATE') {
    emit('update:filter', val)
  }
}

function onMoreCommand(cmd: string) {
  if (cmd === 'export') {
    emit('exportCsv')
  } else if (cmd === 'batch') {
    emit('update:batchMode', !props.batchMode)
    if (props.batchMode) emit('clearSelection')
  }
}

function exitBatch() {
  emit('update:batchMode', false)
  emit('clearSelection')
}
</script>

<template>
  <div class="inbox-bar">
    <div class="inbox-bar__main">
      <div class="inbox-bar__left">
        <el-radio-group :model-value="filter" size="small" @change="onFilterChange">
          <el-radio-button label="all">全部</el-radio-button>
          <el-radio-button label="PENDING_CONFIRM">待确认</el-radio-button>
          <el-radio-button label="CANDIDATE">候选</el-radio-button>
        </el-radio-group>
      </div>

      <div class="inbox-bar__right">
        <el-button size="small" @click="emit('openHistory')">历史记录</el-button>
        <el-button size="small" :loading="loading" @click="emit('refresh')">刷新</el-button>

        <el-dropdown
          v-if="canExport || canBatch"
          trigger="click"
          @command="onMoreCommand"
        >
          <el-button size="small" :loading="exporting">
            更多 <span class="inbox-bar__caret" aria-hidden="true">▾</span>
          </el-button>
          <template #dropdown>
            <el-dropdown-menu>
              <el-dropdown-item v-if="canBatch" command="batch">
                {{ batchMode ? '退出批量管理' : '批量管理' }}
              </el-dropdown-item>
              <el-dropdown-item v-if="canExport" command="export">
                导出 CSV
              </el-dropdown-item>
            </el-dropdown-menu>
          </template>
        </el-dropdown>
      </div>
    </div>

    <transition name="batch-slide">
      <div v-if="showBatchBar" class="inbox-bar__batch">
        <div class="inbox-bar__batch-left">
          <el-checkbox :model-value="allSelected" @change="emit('toggleAll')">全选</el-checkbox>
          <span class="inbox-bar__count">
            已选 <strong>{{ selectedCount }}</strong> / {{ batchLimit }}
          </span>
          <span v-if="overLimit" class="inbox-bar__warn">一次最多操作 {{ batchLimit }} 条</span>
        </div>

        <div class="inbox-bar__batch-right">
          <el-button
            v-if="optimizableSelectedCount > 0"
            size="small"
            class="inbox-bar__ai-btn"
            :disabled="overLimit || batchBusy !== null"
            :loading="batchBusy === 'OPTIMIZE'"
            @click="emit('batchAiOptimize')"
          >
            ✨ 批量 AI 优化 ({{ optimizableSelectedCount }}条)
          </el-button>
          <el-button
            size="small"
            type="primary"
            :disabled="selectedCount === 0 || overLimit || batchBusy !== null"
            :loading="batchBusy === 'CONFIRM'"
            @click="emit('batchConfirm')"
          >
            批量确认（{{ selectedCount }}）
          </el-button>
          <el-button
            size="small"
            :disabled="selectedCount === 0 || overLimit || batchBusy !== null"
            :loading="batchBusy === 'CANCEL'"
            @click="emit('batchCancel')"
          >
            批量忽略
          </el-button>
          <el-button size="small" text @click="exitBatch">取消</el-button>
        </div>
      </div>
    </transition>
  </div>
</template>

<style scoped>
.inbox-bar {
  display: flex;
  flex-direction: column;
  gap: 10px;
  margin-bottom: 14px;
}

.inbox-bar__main {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
}

.inbox-bar__left,
.inbox-bar__right {
  display: flex;
  align-items: center;
  gap: 8px;
}

.inbox-bar__caret {
  margin-left: 3px;
  font-size: 11px;
  opacity: 0.7;
}

.inbox-bar__batch {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 12px;
  flex-wrap: wrap;
  padding: 8px 12px;
  border-radius: 10px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
}

.inbox-bar__batch-left,
.inbox-bar__batch-right {
  display: flex;
  align-items: center;
  gap: 10px;
}

.inbox-bar__count {
  font-size: 12.5px;
  color: var(--ink-soft, #475569);
}

.inbox-bar__warn {
  font-size: 12px;
  color: var(--warn, #b45309);
}

.inbox-bar__ai-btn {
  background: #ffffff;
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine-deep, #145346);
}

.inbox-bar__ai-btn:hover:not(:disabled) {
  background: #ffffff;
  border-color: var(--pine, #1b6b5a);
  color: var(--pine, #1b6b5a);
}

.batch-slide-enter-active,
.batch-slide-leave-active {
  transition: opacity 0.16s ease, transform 0.16s ease;
}

.batch-slide-enter-from,
.batch-slide-leave-to {
  opacity: 0;
  transform: translateY(-4px);
}
</style>
