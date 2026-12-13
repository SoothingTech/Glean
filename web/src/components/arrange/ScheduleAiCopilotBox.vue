<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import type { CopilotMentionOption, CopilotTurn } from '@/types/api'

const props = defineProps<{
  embedded?: boolean
  previewActive: boolean
  generating: boolean
  applying: boolean
  canSubmitInitial: boolean
  activeTempConstraints: string[]
  constraintsDirty: boolean
  chatHistory: CopilotTurn[]
  mentionOptions: CopilotMentionOption[]
  rememberedHabits: Set<string>
  rememberingHabit: string | null
}>()

const emit = defineEmits<{
  submitInitial: [payload: { instruction: string; mentionedTaskIds: string[] }]
  submitRefine: [payload: { instruction: string; mentionedTaskIds: string[] }]
  cancelGenerate: []
  removeConstraint: [index: number]
  rememberHabit: [content: string]
}>()

const QUICK_CHIPS = ['把明天下午空出来', '同地点尽量放同一天', '这周分散排别太满']

const textareaRef = ref<HTMLTextAreaElement | null>(null)
const chatScrollRef = ref<HTMLElement | null>(null)

const draftText = ref('')
const chatCollapsed = ref(false)

/** 维护已插入的 @[展示文案] -> taskId 精确绑定，删除文本后自动失效 */
interface MentionBinding {
  token: string
  taskId: string
}
const mentionBindings = ref<MentionBinding[]>([])

// ---------- @ 悬浮选择菜单状态 ----------
const mentionOpen = ref(false)
const mentionQuery = ref('')
const mentionTriggerPos = ref(-1)
const mentionActiveIdx = ref(0)

const filteredMentions = computed<CopilotMentionOption[]>(() => {
  const q = mentionQuery.value.trim().toLowerCase()
  const base = q
    ? props.mentionOptions.filter((opt) => opt.title.toLowerCase().includes(q))
    : props.mentionOptions
  return base.slice(0, 12)
})

const flexibleMentions = computed(() =>
  filteredMentions.value.filter((o) => o.kind === 'FLEXIBLE'),
)
const fixedMentions = computed(() =>
  filteredMentions.value.filter((o) => o.kind === 'FIXED'),
)
const flatMentions = computed(() => [...flexibleMentions.value, ...fixedMentions.value])

watch(flatMentions, (list) => {
  if (mentionActiveIdx.value >= list.length) {
    mentionActiveIdx.value = 0
  }
})

watch(
  () => props.chatHistory.length,
  async () => {
    chatCollapsed.value = false
    await nextTick()
    if (chatScrollRef.value) {
      chatScrollRef.value.scrollTop = chatScrollRef.value.scrollHeight
    }
  },
)

const placeholderText = computed(() =>
  props.previewActive
    ? '继续对话微调当前方案（输入 @ 可引用任务，Enter 发送 / Shift+Enter 换行）'
    : '可选：补充本次排程要求（如：明天下午空出来、同地点顺路放一起），输入 @ 引用任务 · Enter 生成 / Shift+Enter 换行',
)

const canRefineSend = computed(
  () =>
    !props.generating &&
    !props.applying &&
    (draftText.value.trim().length > 0 || props.constraintsDirty),
)

function autoResize() {
  const el = textareaRef.value
  if (!el) return
  el.style.height = 'auto'
  el.style.height = `${Math.min(156, Math.max(44, el.scrollHeight))}px`
}

function buildUniqueToken(option: CopilotMentionOption): string {
  // 若已有绑定直接复用同 token
  const existing = mentionBindings.value.find((b) => b.taskId === option.taskId)
  if (existing) return existing.token

  const sameTitle = props.mentionOptions.filter((o) => o.title === option.title)
  if (sameTitle.length <= 1) {
    return `@[${option.title}]`
  }
  const idx = sameTitle.findIndex((o) => o.taskId === option.taskId)
  return `@[${option.title}#${idx >= 0 ? idx + 1 : 2}]`
}

function registerBinding(token: string, taskId: string) {
  if (!mentionBindings.value.some((b) => b.token === token && b.taskId === taskId)) {
    mentionBindings.value = [...mentionBindings.value, { token, taskId }]
  }
}

/** 供父组件（待排池 / Diff 行「@ 引用」按钮）或下拉选择调用：在光标处插入 @[任务名] */
function insertTaskMention(option: CopilotMentionOption, replaceAtTrigger = false) {
  const token = buildUniqueToken(option)
  registerBinding(token, option.taskId)

  const el = textareaRef.value
  const current = draftText.value
  let start = el ? el.selectionStart : current.length
  let end = el ? el.selectionEnd : current.length

  if (replaceAtTrigger && mentionTriggerPos.value >= 0 && mentionTriggerPos.value <= start) {
    start = mentionTriggerPos.value
  }

  const before = current.slice(0, start)
  const after = current.slice(end)
  const needSpaceBefore = before.length > 0 && !/[\s(（,，、;；]$/.test(before)
  const inserted = `${needSpaceBefore ? ' ' : ''}${token} `

  draftText.value = `${before}${inserted}${after}`
  mentionOpen.value = false
  mentionQuery.value = ''
  mentionTriggerPos.value = -1

  const nextCursor = before.length + inserted.length
  void nextTick(() => {
    autoResize()
    if (textareaRef.value) {
      textareaRef.value.focus()
      textareaRef.value.setSelectionRange(nextCursor, nextCursor)
    }
  })
}

function openMentionPickerByButton() {
  if (props.generating || props.mentionOptions.length === 0) return
  const el = textareaRef.value
  const pos = el ? el.selectionStart : draftText.value.length
  const before = draftText.value.slice(0, pos)
  const after = draftText.value.slice(el ? el.selectionEnd : pos)
  draftText.value = `${before}@${after}`
  mentionTriggerPos.value = pos
  mentionQuery.value = ''
  mentionActiveIdx.value = 0
  mentionOpen.value = true
  void nextTick(() => {
    autoResize()
    if (textareaRef.value) {
      textareaRef.value.focus()
      textareaRef.value.setSelectionRange(pos + 1, pos + 1)
    }
  })
}

function detectAtTrigger() {
  const el = textareaRef.value
  if (!el || props.mentionOptions.length === 0) {
    mentionOpen.value = false
    return
  }
  const cursor = el.selectionStart
  const before = draftText.value.slice(0, cursor)
  const match = before.match(/(?:^|[\s,，。；;、])@([^\s@[\]]{0,24})$/)
  if (!match) {
    mentionOpen.value = false
    mentionTriggerPos.value = -1
    return
  }
  const query = match[1] ?? ''
  mentionTriggerPos.value = cursor - query.length - 1
  mentionQuery.value = query
  mentionActiveIdx.value = 0
  mentionOpen.value = true
}

function onInput() {
  autoResize()
  detectAtTrigger()
}

function onKeydown(e: KeyboardEvent) {
  if (mentionOpen.value && flatMentions.value.length > 0) {
    if (e.key === 'ArrowDown') {
      e.preventDefault()
      mentionActiveIdx.value = (mentionActiveIdx.value + 1) % flatMentions.value.length
      return
    }
    if (e.key === 'ArrowUp') {
      e.preventDefault()
      mentionActiveIdx.value =
        (mentionActiveIdx.value - 1 + flatMentions.value.length) % flatMentions.value.length
      return
    }
    if (e.key === 'Enter' || e.key === 'Tab') {
      e.preventDefault()
      const picked = flatMentions.value[mentionActiveIdx.value]
      if (picked) insertTaskMention(picked, true)
      return
    }
    if (e.key === 'Escape') {
      e.preventDefault()
      mentionOpen.value = false
      return
    }
  }

  // Enter 发送，Shift + Enter 换行（中文输入法组字期间绝不误触发送）
  if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) {
    e.preventDefault()
    triggerSubmit()
  }
}

function appendQuickChip(text: string) {
  if (props.generating) return
  const cur = draftText.value.trim()
  draftText.value = cur ? `${cur}\n${text}` : text
  void nextTick(() => {
    autoResize()
    textareaRef.value?.focus()
  })
}

function collectMentionedTaskIds(text: string): string[] {
  const ids = new Set<string>()
  for (const b of mentionBindings.value) {
    if (text.includes(b.token)) {
      ids.add(b.taskId)
    }
  }
  // 兜底匹配用户手动输入的 @[精确任务标题]
  for (const opt of props.mentionOptions) {
    if (text.includes(`@[${opt.title}]`)) {
      ids.add(opt.taskId)
    }
  }
  return Array.from(ids)
}

function clearDraft() {
  draftText.value = ''
  mentionBindings.value = []
  mentionOpen.value = false
  void nextTick(() => autoResize())
}

function triggerSubmit() {
  if (props.generating || props.applying) return
  const text = draftText.value.trim()
  const mentionedTaskIds = collectMentionedTaskIds(text)

  if (props.previewActive) {
    if (!text && !props.constraintsDirty) return
    emit('submitRefine', { instruction: text, mentionedTaskIds })
    clearDraft()
  } else {
    if (!props.canSubmitInitial) return
    emit('submitInitial', { instruction: text, mentionedTaskIds })
    clearDraft()
  }
}

/** 供气泡高亮展示用户指令中的 @[任务名] 片段 */
function splitMentionSegments(text: string): Array<{ text: string; isMention: boolean }> {
  const parts: Array<{ text: string; isMention: boolean }> = []
  const regex = /@\[[^\]]+\]/g
  let lastIndex = 0
  let match: RegExpExecArray | null
  while ((match = regex.exec(text)) !== null) {
    if (match.index > lastIndex) {
      parts.push({ text: text.slice(lastIndex, match.index), isMention: false })
    }
    parts.push({ text: match[0], isMention: true })
    lastIndex = regex.lastIndex
  }
  if (lastIndex < text.length) {
    parts.push({ text: text.slice(lastIndex), isMention: false })
  }
  return parts.length > 0 ? parts : [{ text, isMention: false }]
}

/** 获取当前输入框尚未发送的生成前指令（供顶部主按钮点击时一并带上） */
function consumeDraftPayload(): { instruction: string; mentionedTaskIds: string[] } {
  const text = draftText.value.trim()
  const mentionedTaskIds = collectMentionedTaskIds(text)
  clearDraft()
  return { instruction: text, mentionedTaskIds }
}

defineExpose({
  insertTaskMention,
  clearDraft,
  consumeDraftPayload,
})
</script>

<template>
  <div class="copilot-card" :class="{ 'is-embedded': embedded }" aria-label="AI 排程对话微调">
    <!-- 紧凑对话流（已有预览且有对话记录时展示，默认展开且可收起让 Diff 居中主角） -->
    <div v-if="previewActive && chatHistory.length > 0" class="chat-sec">
      <div class="chat-sec__head">
        <span class="chat-sec__title">✨ 对话微调记录（最近 {{ chatHistory.length }} 轮）</span>
        <button type="button" class="chat-toggle" @click="chatCollapsed = !chatCollapsed">
          {{ chatCollapsed ? '展开对话' : '收起' }}
        </button>
      </div>

      <div v-if="!chatCollapsed" ref="chatScrollRef" class="chat-stream">
        <div v-for="(turn, idx) in chatHistory" :key="`${turn.at}-${idx}`" class="chat-pair">
          <div class="bubble bubble--user">
            <span class="bubble__role">我</span>
            <p class="bubble__body">
              <template v-for="(seg, sIdx) in splitMentionSegments(turn.userInstruction)" :key="sIdx">
                <span v-if="seg.isMention" class="mention-inline">{{ seg.text }}</span>
                <span v-else>{{ seg.text }}</span>
              </template>
            </p>
          </div>

          <div class="bubble bubble--ai">
            <span class="bubble__role bubble__role--ai">AI</span>
            <div class="bubble__content">
              <p class="bubble__body">{{ turn.reply }}</p>

              <!-- 冲突直白提示 -->
              <ul v-if="turn.conflicts && turn.conflicts.length > 0" class="conflict-list">
                <li v-for="(c, cIdx) in turn.conflicts" :key="cIdx" class="conflict-item">
                  ⚠ {{ c }}
                </li>
              </ul>

              <!-- 识别到长期意愿时，提供一键写入左侧「AI 排程习惯」的轻量按钮 -->
              <div v-if="turn.suggestedHabit" class="habit-suggest">
                <span class="habit-suggest__text">检测到长期偏好：「{{ turn.suggestedHabit }}」</span>
                <button
                  v-if="!rememberedHabits.has(turn.suggestedHabit)"
                  type="button"
                  class="habit-suggest__btn"
                  :disabled="rememberingHabit === turn.suggestedHabit"
                  @click="emit('rememberHabit', turn.suggestedHabit)"
                >
                  {{ rememberingHabit === turn.suggestedHabit ? '保存中…' : '+ 记住为长期排程习惯' }}
                </button>
                <span v-else class="habit-suggest__done">✓ 已记住至左侧习惯</span>
              </div>
            </div>
          </div>
        </div>
      </div>
    </div>

    <!-- 显性「本次临时要求」标签栏（防遗忘、省 Token，支持点 × 移除后显式触发重排） -->
    <div v-if="activeTempConstraints.length > 0 || constraintsDirty" class="temp-bar">
      <span class="temp-bar__label">本次临时要求</span>
      <div class="temp-bar__pills">
        <span
          v-for="(c, idx) in activeTempConstraints"
          :key="`${c}-${idx}`"
          class="temp-pill"
        >
          <span>{{ c }}</span>
          <button
            type="button"
            class="temp-pill__x"
            :disabled="generating"
            :aria-label="`移除临时要求：${c}`"
            title="移除该条临时要求"
            @click="emit('removeConstraint', idx)"
          >
            ×
          </button>
        </span>
        <span v-if="activeTempConstraints.length === 0 && constraintsDirty" class="temp-bar__empty">
          已清空临时要求
        </span>
      </div>
      <button
        v-if="previewActive && constraintsDirty"
        type="button"
        class="temp-bar__rerun"
        :disabled="generating || applying"
        @click="triggerSubmit"
      >
        按更新后要求重排
      </button>
    </div>

    <!-- 多行对话输入框 + @ 悬浮任务引用菜单 -->
    <div class="composer">
      <!-- @ 悬浮菜单 -->
      <div v-if="mentionOpen && flatMentions.length > 0" class="mention-pop" role="listbox">
        <div class="mention-pop__head">选择要精准引用的任务（↑↓ 选择，Enter 插入）</div>
        <div v-if="flexibleMentions.length > 0" class="mention-pop__sec">
          <div class="mention-pop__label">待排弹性待办</div>
          <button
            v-for="opt in flexibleMentions"
            :key="opt.taskId"
            type="button"
            class="mention-opt"
            :class="{ 'is-active': flatMentions[mentionActiveIdx]?.taskId === opt.taskId }"
            @mousedown.prevent="insertTaskMention(opt, true)"
          >
            <span class="mention-opt__title">{{ opt.title }}</span>
            <span v-if="opt.meta" class="mention-opt__meta mono">{{ opt.meta }}</span>
          </button>
        </div>
        <div v-if="fixedMentions.length > 0" class="mention-pop__sec">
          <div class="mention-pop__label">固定日程（不可移动 · 仅作参考锚点）</div>
          <button
            v-for="opt in fixedMentions"
            :key="opt.taskId"
            type="button"
            class="mention-opt"
            :class="{ 'is-active': flatMentions[mentionActiveIdx]?.taskId === opt.taskId }"
            @mousedown.prevent="insertTaskMention(opt, true)"
          >
            <span class="mention-opt__title">🔒 {{ opt.title }}</span>
            <span v-if="opt.meta" class="mention-opt__meta mono">{{ opt.meta }}</span>
          </button>
        </div>
      </div>

      <textarea
        ref="textareaRef"
        v-model="draftText"
        rows="2"
        maxlength="600"
        class="composer__input"
        :disabled="generating || applying"
        :placeholder="placeholderText"
        @input="onInput"
        @click="detectAtTrigger"
        @keydown="onKeydown"
      />

      <div class="composer__foot">
        <div class="composer__chips">
          <button
            type="button"
            class="at-btn"
            :disabled="generating || mentionOptions.length === 0"
            title="插入任务引用，避免模型认错任务"
            @click="openMentionPickerByButton"
          >
            @ 引用任务
          </button>
          <button
            v-for="chip in QUICK_CHIPS"
            :key="chip"
            type="button"
            class="quick-chip"
            :disabled="generating"
            @click="appendQuickChip(chip)"
          >
            {{ chip }}
          </button>
        </div>

        <div class="composer__send">
          <el-button
            v-if="generating"
            size="small"
            type="danger"
            plain
            @click="emit('cancelGenerate')"
          >
            取消
          </el-button>
          <el-button
            v-else-if="previewActive"
            size="small"
            type="primary"
            :disabled="!canRefineSend"
            @click="triggerSubmit"
          >
            发送微调
          </el-button>
          <el-button
            v-else
            size="small"
            type="primary"
            :disabled="!canSubmitInitial"
            @click="triggerSubmit"
          >
            ✨ 生成 AI 排程方案
          </el-button>
        </div>
      </div>
    </div>
  </div>
</template>

<style scoped>
.copilot-card {
  background: var(--paper, #ffffff);
  border: 1px solid var(--pine-border, #cbe5dc);
  border-radius: var(--radius-card, 16px);
  box-shadow: var(--shadow-card, 0 2px 12px rgba(15, 35, 30, 0.04));
  overflow: visible;
}

.copilot-card.is-embedded {
  background: transparent;
  border: 0;
  border-top: 1px solid var(--line, #e6ecea);
  border-radius: 0;
  box-shadow: none;
}

.chat-sec {
  border-bottom: 1px solid var(--line, #e6ecea);
}

.chat-sec__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 9px 18px 7px;
  background: #f8fbfa;
  border-radius: 16px 16px 0 0;
}

.copilot-card.is-embedded .chat-sec__head {
  border-radius: 0;
}

.chat-sec__title {
  font-size: 12px;
  font-weight: 600;
  color: var(--pine-deep, #145346);
}

.chat-toggle {
  border: 0;
  background: transparent;
  color: var(--muted, #64748b);
  font-family: inherit;
  font-size: 11.5px;
  cursor: pointer;
}

.chat-toggle:hover {
  color: var(--pine, #1b6b5a);
}

.chat-stream {
  max-height: 196px;
  overflow-y: auto;
  padding: 8px 16px 12px;
  display: flex;
  flex-direction: column;
  gap: 10px;
  background: #fbfdfc;
}

.chat-pair {
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.bubble {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  font-size: 12.5px;
  line-height: 1.5;
}

.bubble__role {
  flex-shrink: 0;
  min-width: 24px;
  height: 20px;
  line-height: 20px;
  text-align: center;
  border-radius: 6px;
  background: #e2e8f0;
  color: #334155;
  font-size: 10.5px;
  font-weight: 700;
  margin-top: 1px;
}

.bubble__role--ai {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.bubble__content {
  flex: 1;
  min-width: 0;
  display: flex;
  flex-direction: column;
  gap: 6px;
}

.bubble__body {
  margin: 0;
  color: var(--ink, #1e293b);
  white-space: pre-wrap;
  word-break: break-word;
}

.mention-inline {
  display: inline-block;
  padding: 0 5px;
  margin: 0 1px;
  border-radius: 5px;
  background: var(--pine-soft, #edf6f3);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine-deep, #145346);
  font-weight: 600;
  font-size: 12px;
}

.conflict-list {
  list-style: none;
  margin: 0;
  padding: 7px 10px;
  border-radius: 8px;
  background: #fffbeb;
  border: 1px solid #f2d590;
  color: #92400e;
  font-size: 12px;
  display: flex;
  flex-direction: column;
  gap: 3px;
}

.habit-suggest {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 10px;
  padding: 6px 10px;
  border-radius: 8px;
  background: var(--pine-soft, #edf6f3);
  border: 1px dashed var(--pine-border, #cbe5dc);
  font-size: 11.5px;
}

.habit-suggest__text {
  color: var(--pine-deep, #145346);
}

.habit-suggest__btn {
  padding: 2px 9px;
  border-radius: 999px;
  border: 1px solid var(--pine, #1b6b5a);
  background: var(--paper, #ffffff);
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
}

.habit-suggest__btn:hover:not(:disabled) {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.habit-suggest__done {
  color: var(--pine, #1b6b5a);
  font-weight: 600;
}

/* 显性临时约束栏 */
.temp-bar {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px 8px;
  padding: 9px 16px;
  background: #f6faf8;
  border-bottom: 1px solid var(--line, #e6ecea);
}

.temp-bar__label {
  font-size: 11.5px;
  font-weight: 600;
  color: var(--muted, #64748b);
  flex-shrink: 0;
}

.temp-bar__pills {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
  flex: 1;
  min-width: 0;
}

.temp-pill {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 2px 6px 2px 9px;
  border-radius: 999px;
  background: var(--paper, #ffffff);
  border: 1px solid var(--pine-border, #cbe5dc);
  color: var(--pine-deep, #145346);
  font-size: 11.5px;
  font-weight: 500;
}

.temp-pill__x {
  width: 16px;
  height: 16px;
  border: 0;
  border-radius: 999px;
  background: transparent;
  color: var(--muted, #64748b);
  font-size: 13px;
  line-height: 1;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.temp-pill__x:hover:not(:disabled) {
  background: #fee2e2;
  color: #dc2626;
}

.temp-bar__empty {
  font-size: 11.5px;
  color: var(--muted, #64748b);
}

.temp-bar__rerun {
  padding: 3px 10px;
  border-radius: 999px;
  border: 1px solid var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
}

.temp-bar__rerun:hover:not(:disabled) {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

/* 多行输入区与 @ 菜单 */
.composer {
  position: relative;
  padding: 12px 16px;
  display: flex;
  flex-direction: column;
  gap: 9px;
}

.mention-pop {
  position: absolute;
  left: 16px;
  right: 16px;
  bottom: calc(100% - 4px);
  z-index: 40;
  max-height: 240px;
  overflow-y: auto;
  background: var(--paper, #ffffff);
  border: 1px solid var(--line-strong, #d5dfdc);
  border-radius: 12px;
  box-shadow: 0 12px 28px rgba(15, 35, 30, 0.14);
  padding: 6px;
}

.mention-pop__head {
  padding: 4px 8px 6px;
  font-size: 11px;
  color: var(--muted, #64748b);
  border-bottom: 1px solid var(--line, #e6ecea);
}

.mention-pop__sec {
  padding-top: 5px;
}

.mention-pop__label {
  padding: 2px 8px 4px;
  font-size: 10.5px;
  font-weight: 600;
  color: var(--muted, #64748b);
}

.mention-opt {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  width: 100%;
  padding: 6px 8px;
  border: 0;
  border-radius: 8px;
  background: transparent;
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 12.5px;
  text-align: left;
  cursor: pointer;
}

.mention-opt:hover,
.mention-opt.is-active {
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
}

.mention-opt__title {
  font-weight: 500;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mention-opt__meta {
  flex-shrink: 0;
  font-size: 11px;
  color: var(--muted, #64748b);
}

.composer__input {
  width: 100%;
  min-height: 44px;
  max-height: 156px;
  padding: 9px 11px;
  border: 1px solid var(--line-strong, #d5dfdc);
  border-radius: 10px;
  background: var(--surface, #f8fafb);
  color: var(--ink, #1e293b);
  font-family: inherit;
  font-size: 13px;
  line-height: 1.5;
  resize: none;
  outline: none;
  transition: border-color 140ms ease, background-color 140ms ease;
}

.composer__input:focus {
  border-color: var(--pine, #1b6b5a);
  background: var(--paper, #ffffff);
}

.composer__foot {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
}

.composer__chips {
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 6px;
}

.at-btn {
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-family: inherit;
  font-size: 11.5px;
  font-weight: 600;
  cursor: pointer;
}

.at-btn:hover:not(:disabled) {
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.at-btn:disabled {
  opacity: 0.45;
  cursor: not-allowed;
}

.quick-chip {
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
  color: var(--ink-soft, #475569);
  font-family: inherit;
  font-size: 11.5px;
  cursor: pointer;
}

.quick-chip:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.composer__send {
  margin-left: auto;
}
</style>
