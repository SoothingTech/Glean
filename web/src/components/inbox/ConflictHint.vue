<script setup lang="ts">
import type { PlanConflict, SuggestedSlot } from '@/types/api'

defineProps<{
  conflicts: PlanConflict[]
  suggestedSlots: SuggestedSlot[]
  busy: boolean
}>()

const emit = defineEmits<{
  applySlot: [slot: SuggestedSlot]
}>()

function formatRange(startIso: string, endIso: string): string {
  const s = new Date(startIso)
  const e = new Date(endIso)
  if (Number.isNaN(s.getTime()) || Number.isNaN(e.getTime())) return ''
  const pad = (n: number) => String(n).padStart(2, '0')
  return `${pad(s.getHours())}:${pad(s.getMinutes())}–${pad(e.getHours())}:${pad(e.getMinutes())}`
}

function truncateTitle(title: string | null | undefined, maxChars = 18): string {
  if (!title) return '已有日程'
  const cps = Array.from(title.trim())
  return cps.length > maxChars ? `${cps.slice(0, maxChars).join('')}…` : title.trim()
}
</script>

<template>
  <div v-if="conflicts.length > 0" class="conflict-box" role="alert">
    <div class="conflict-box__head">
      <span class="conflict-box__icon" aria-hidden="true">⚠</span>
      <div class="conflict-box__lines">
        <div
          v-for="c in conflicts"
          :key="c.planId"
          class="conflict-box__line"
          :title="c.title"
        >
          与「<strong class="conflict-box__title">{{ truncateTitle(c.title, 18) }}</strong>」{{ formatRange(c.start, c.end) }} 冲突
        </div>
      </div>
    </div>

    <div v-if="suggestedSlots.length > 0" class="conflict-box__slots">
      <span class="conflict-box__hint">空闲建议：</span>
      <el-tooltip
        v-for="slot in suggestedSlots"
        :key="slot.start"
        :content="`将待办时间调整为 ${slot.label}`"
        placement="top"
        :show-after="200"
      >
        <button
          type="button"
          class="slot-chip"
          :disabled="busy"
          @click="emit('applySlot', slot)"
        >
          改至 {{ slot.label }}
        </button>
      </el-tooltip>
    </div>
  </div>
</template>

<style scoped>
.conflict-box {
  margin-top: 4px;
  padding: 9px 12px;
  min-width: 0;
  max-width: 100%;
  box-sizing: border-box;
  border-radius: 10px;
  background: var(--danger-soft, #fef2f2);
  border: 1px solid var(--danger-border, #fecaca);
  display: flex;
  flex-direction: column;
  gap: 8px;
  overflow: hidden;
}

.conflict-box__head {
  display: flex;
  align-items: flex-start;
  gap: 7px;
  min-width: 0;
  font-size: 12.5px;
  color: #991b1b;
  line-height: 1.5;
}

.conflict-box__icon {
  flex-shrink: 0;
  font-size: 13px;
}

.conflict-box__lines {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.conflict-box__line {
  min-width: 0;
  word-break: break-word;
  overflow-wrap: anywhere;
}

.conflict-box__title {
  word-break: break-word;
  overflow-wrap: anywhere;
}

.conflict-box__slots {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.conflict-box__hint {
  font-size: 12px;
  color: #7f1d1d;
}

.slot-chip {
  height: 26px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--pine, #1b6b5a);
  background: #ffffff;
  color: var(--pine-deep, #145346);
  font-size: 12px;
  font-weight: 500;
  font-family: inherit;
  cursor: pointer;
  transition: background-color 0.15s ease, color 0.15s ease;
}

.slot-chip:hover:not(:disabled) {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.slot-chip:disabled {
  opacity: 0.6;
  cursor: wait;
}
</style>
