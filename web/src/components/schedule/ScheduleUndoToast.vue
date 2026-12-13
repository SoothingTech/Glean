<script setup lang="ts">
export interface ScheduleUndoState {
  key: string
  message: string
  undoing: boolean
  canUndo: boolean
  undoLabel?: string
  durationMs?: number
}

defineProps<{
  state: ScheduleUndoState | null
}>()

const emit = defineEmits<{
  undo: []
  dismiss: []
}>()
</script>

<template>
  <Teleport to="body">
    <transition name="sched-undo-pop">
      <div v-if="state" class="sched-undo" role="status" aria-live="polite">
        <span class="sched-undo__msg">{{ state.message }}</span>
        <el-button
          v-if="state.canUndo"
          size="small"
          type="primary"
          text
          class="sched-undo__btn"
          :loading="state.undoing"
          @click="emit('undo')"
        >
          {{ state.undoLabel || '撤销' }}
        </el-button>
        <button
          type="button"
          class="sched-undo__close"
          aria-label="关闭提示"
          @click="emit('dismiss')"
        >
          ×
        </button>
        <span
          :key="state.key"
          class="sched-undo__bar"
          :style="{ '--undo-duration': `${(state.durationMs ?? 5000) / 1000}s` }"
        />
      </div>
    </transition>
  </Teleport>
</template>

<style scoped>
.sched-undo {
  position: fixed;
  left: 50%;
  bottom: 26px;
  transform: translateX(-50%);
  z-index: 2200;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  max-width: min(440px, calc(100vw - 32px));
  padding: 9px 12px 11px 16px;
  border-radius: 12px;
  background: #1e293b;
  color: #f8fafc;
  box-shadow: 0 12px 30px rgba(15, 23, 42, 0.24);
  overflow: hidden;
}

.sched-undo__msg {
  font-size: 13px;
  line-height: 1.4;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.sched-undo__btn {
  --el-color-primary: #78d5be;
  color: #78d5be !important;
  font-weight: 600;
  padding: 2px 6px;
  flex-shrink: 0;
}

.sched-undo__btn:hover {
  color: #a7ebda !important;
}

.sched-undo__close {
  border: none;
  background: transparent;
  color: #94a3b8;
  font-size: 16px;
  line-height: 1;
  padding: 0 2px;
  cursor: pointer;
}

.sched-undo__close:hover {
  color: #ffffff;
}

.sched-undo__bar {
  position: absolute;
  left: 0;
  bottom: 0;
  height: 2.5px;
  width: 100%;
  background: #488c7d;
  transform-origin: left center;
  animation: schedUndoCountdown var(--undo-duration, 5s) linear forwards;
}

@keyframes schedUndoCountdown {
  from {
    transform: scaleX(1);
  }
  to {
    transform: scaleX(0);
  }
}

.sched-undo-pop-enter-active,
.sched-undo-pop-leave-active {
  transition: opacity 0.18s ease, transform 0.18s ease;
}

.sched-undo-pop-enter-from,
.sched-undo-pop-leave-to {
  opacity: 0;
  transform: translate(-50%, 10px);
}
</style>
