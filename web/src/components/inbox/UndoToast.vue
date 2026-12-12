<script setup lang="ts">
export interface UndoToastState {
  taskId: string
  message: string
  undoing: boolean
}

defineProps<{
  state: UndoToastState | null
}>()

const emit = defineEmits<{
  undo: [taskId: string]
  dismiss: []
}>()
</script>

<template>
  <transition name="undo-pop">
    <div v-if="state" class="undo-toast" role="status" aria-live="polite">
      <span class="undo-toast__msg">{{ state.message }}</span>
      <el-button
        size="small"
        type="primary"
        text
        class="undo-toast__btn"
        :loading="state.undoing"
        @click="emit('undo', state.taskId)"
      >
        撤销
      </el-button>
      <button
        type="button"
        class="undo-toast__close"
        aria-label="关闭提示"
        @click="emit('dismiss')"
      >
        ×
      </button>
      <span :key="state.taskId + state.message" class="undo-toast__bar" />
    </div>
  </transition>
</template>

<style scoped>
.undo-toast {
  position: fixed;
  left: 50%;
  bottom: 26px;
  transform: translateX(-50%);
  z-index: 2100;
  display: inline-flex;
  align-items: center;
  gap: 8px;
  max-width: min(360px, calc(100vw - 32px));
  padding: 9px 12px 11px 16px;
  border-radius: 12px;
  background: #1e293b;
  color: #f8fafc;
  box-shadow: 0 10px 28px rgba(15, 23, 42, 0.22);
  overflow: hidden;
}

.undo-toast__msg {
  font-size: 13px;
  line-height: 1.4;
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}

.undo-toast__btn {
  --el-color-primary: #78d5be;
  color: #78d5be !important;
  font-weight: 600;
  padding: 2px 6px;
  flex-shrink: 0;
}

.undo-toast__btn:hover {
  color: #a7ebda !important;
}

.undo-toast__close {
  border: none;
  background: transparent;
  color: #94a3b8;
  font-size: 16px;
  line-height: 1;
  padding: 0 2px;
  cursor: pointer;
}

.undo-toast__close:hover {
  color: #ffffff;
}

.undo-toast__bar {
  position: absolute;
  left: 0;
  bottom: 0;
  height: 2.5px;
  width: 100%;
  background: #488c7d;
  transform-origin: left center;
  animation: undo-countdown 5s linear forwards;
}

@keyframes undo-countdown {
  from {
    transform: scaleX(1);
  }
  to {
    transform: scaleX(0);
  }
}

.undo-pop-enter-active,
.undo-pop-leave-active {
  transition: opacity 0.18s ease, transform 0.18s ease;
}

.undo-pop-enter-from,
.undo-pop-leave-to {
  opacity: 0;
  transform: translate(-50%, 10px);
}
</style>
