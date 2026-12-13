<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { useAutoScheduleStore } from '@/stores/autoSchedule'
import { notifyError } from '@/api/http'
import { AUTO_SCHEDULE_MODES, getAutoScheduleMeta } from '@/utils/inboxLabels'
import type { AutoScheduleMode } from '@/types/api'

const router = useRouter()
const store = useAutoScheduleStore()
const open = ref(false)

const currentMeta = computed(() => getAutoScheduleMeta(store.mode))

async function choose(code: AutoScheduleMode) {
  if (store.saving || code === store.mode) return
  try {
    await store.setMode(code)
    ElMessage.success(`已切换为「${getAutoScheduleMeta(code).name}」`)
  } catch (error) {
    notifyError(error)
  }
}

function goConsent() {
  open.value = false
  void router.push({ name: 'consent', hash: '#auto-schedule' })
}

onMounted(() => {
  void store.load()
})
</script>

<template>
  <el-popover
    v-model:visible="open"
    placement="bottom-end"
    :width="368"
    trigger="click"
    popper-class="auto-rule-popover"
  >
    <template #reference>
      <button
        type="button"
        class="rule-chip"
        :class="{ 'is-open': open }"
        aria-label="自动入程规则"
      >
        <span class="rule-chip__label">自动入程：</span>
        <span class="rule-chip__value">{{ currentMeta.shortLabel }}</span>
        <span class="rule-chip__caret" aria-hidden="true">▾</span>
      </button>
    </template>

    <div class="rule-panel">
      <div class="rule-panel__head">
        <div class="rule-panel__title">自动入程规则</div>
        <div class="rule-panel__sub">决定新识别的事项是直接写入日程，还是先拦入收件箱</div>
      </div>

      <div class="rule-options" role="radiogroup" aria-label="自动入程档位">
        <button
          v-for="item in AUTO_SCHEDULE_MODES"
          :key="item.code"
          type="button"
          class="rule-option"
          :class="{ 'is-active': store.mode === item.code }"
          :disabled="store.saving"
          role="radio"
          :aria-checked="store.mode === item.code"
          @click="choose(item.code)"
        >
          <div class="rule-option__top">
            <span class="rule-option__dot" aria-hidden="true" />
            <span class="rule-option__name">{{ item.name }}</span>
            <span v-if="item.recommended" class="rule-option__rec">推荐</span>
          </div>
          <p class="rule-option__desc">{{ item.desc }}</p>
          <p class="rule-option__ai">{{ item.aiPolicyHint }}</p>
        </button>
      </div>

      <div class="rule-panel__foot">
        <button type="button" class="rule-panel__link" @click="goConsent">
          前往权限控制进行细粒度配置 →
        </button>
      </div>
    </div>
  </el-popover>
</template>

<style scoped>
.rule-chip {
  display: inline-flex;
  align-items: center;
  gap: 2px;
  height: 30px;
  padding: 0 12px;
  border: 1px solid var(--pine-border, #cbe5dc);
  border-radius: 999px;
  background: var(--paper, #ffffff);
  color: var(--ink, #1e293b);
  font-size: 12.5px;
  font-family: inherit;
  cursor: pointer;
  transition: border-color 0.15s ease, background-color 0.15s ease;
}

.rule-chip:hover,
.rule-chip.is-open {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.rule-chip__label {
  color: var(--muted, #64748b);
}

.rule-chip__value {
  font-weight: 600;
  color: var(--pine, #1b6b5a);
}

.rule-chip__caret {
  margin-left: 4px;
  font-size: 11px;
  color: var(--muted, #64748b);
}

.rule-panel__head {
  margin-bottom: 10px;
}

.rule-panel__title {
  font-size: 14px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.rule-panel__sub {
  margin-top: 2px;
  font-size: 12px;
  color: var(--muted, #64748b);
  line-height: 1.5;
}

.rule-options {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.rule-option {
  width: 100%;
  text-align: left;
  padding: 10px 12px;
  border: 1px solid var(--line, #e6ecea);
  border-radius: 10px;
  background: var(--surface, #f8fafb);
  cursor: pointer;
  font-family: inherit;
  transition: border-color 0.15s ease, background-color 0.15s ease;
}

.rule-option:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  background: #ffffff;
}

.rule-option.is-active {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.rule-option:disabled {
  opacity: 0.65;
  cursor: wait;
}

.rule-option__top {
  display: flex;
  align-items: center;
  gap: 7px;
}

.rule-option__dot {
  width: 12px;
  height: 12px;
  border-radius: 50%;
  border: 1.5px solid var(--line-strong, #d5dfdc);
  background: #ffffff;
  flex-shrink: 0;
  position: relative;
}

.rule-option.is-active .rule-option__dot {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine, #1b6b5a);
  box-shadow: inset 0 0 0 2.5px #ffffff;
}

.rule-option__name {
  font-size: 13px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.rule-option__rec {
  font-size: 11px;
  font-weight: 500;
  padding: 1px 6px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.rule-option__desc {
  margin: 5px 0 0 19px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--ink-soft, #475569);
}

.rule-option__ai {
  margin: 4px 0 0 19px;
  font-size: 11.5px;
  line-height: 1.45;
  color: var(--subtle, #94a3b8);
}

.rule-panel__foot {
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px solid var(--line, #e6ecea);
  display: flex;
  justify-content: flex-end;
}

.rule-panel__link {
  border: none;
  background: transparent;
  padding: 0;
  font-size: 12.5px;
  font-family: inherit;
  color: var(--pine, #1b6b5a);
  cursor: pointer;
}

.rule-panel__link:hover {
  text-decoration: underline;
}
</style>
