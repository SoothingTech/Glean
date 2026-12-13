<script setup lang="ts">
import { computed, nextTick, ref } from 'vue'
import { ElMessage } from 'element-plus'
import TimeQuickFix from './TimeQuickFix.vue'
import ConflictHint from './ConflictHint.vue'
import type { InboxItem, InboxMergedSource, SuggestedSlot, TaskPatchBody } from '@/types/api'
import {
  confidenceTooltip,
  formatShortTime,
  formatSourceLine,
  highlightSourceText,
  resolveReasons,
  SOURCE_CHANNEL_META,
  TASK_STATUS_LABELS,
  TASK_TYPE_OPTIONS,
  taskTypeLabel,
} from '@/utils/inboxLabels'

const props = defineProps<{
  item: InboxItem
  expanded: boolean
  selected: boolean
  canBatch: boolean
  busy: boolean
  optimizing?: boolean
  restoring?: boolean
}>()

const emit = defineEmits<{
  toggleExpand: [taskId: string]
  toggleSelect: [taskId: string]
  confirm: [item: InboxItem]
  ignore: [item: InboxItem]
  patch: [item: InboxItem, body: TaskPatchBody]
  applySlot: [item: InboxItem, slot: SuggestedSlot]
  aiOptimize: [item: InboxItem]
  aiRestore: [item: InboxItem]
}>()

const aiStatus = computed(() => {
  if (props.optimizing) return 'PENDING'
  return props.item.aiOptimizeStatus ?? 'NONE'
})
const aiFailedTip = computed(() => {
  const reason = props.item.aiOptimizeReason?.trim()
  return reason ? `上次优化失败：${reason}（点击重试）` : '上次 AI 优化失败，点击重试'
})
const aiDoneReason = computed(
  () => props.item.aiOptimizeReason?.trim() || '已精修待办标题与关键要素',
)

type InlineFieldKey = 'title' | 'senderLabel' | 'placeText' | 'note'
const editingField = ref<InlineFieldKey | null>(null)
const draftValue = ref('')
const inputRef = ref<HTMLInputElement | null>(null)
const showOther = ref(false)
const activeSourceIdx = ref(0)

const conflicts = computed(() => props.item.conflicts ?? [])
const suggestedSlots = computed(() => props.item.suggestedSlots ?? [])
const mergedSources = computed<InboxMergedSource[]>(() => props.item.mergedSources ?? [])
const mergedCount = computed(() => {
  const n = props.item.mergedCount ?? mergedSources.value.length
  return n > 1 ? n : 1
})
const hasMultipleSources = computed(() => mergedCount.value > 1 && mergedSources.value.length > 1)
const activeMergedSource = computed<InboxMergedSource | null>(() => {
  if (!hasMultipleSources.value) return null
  return mergedSources.value[activeSourceIdx.value] ?? mergedSources.value[0] ?? null
})

function formatMergedSourceTab(src: InboxMergedSource, idx: number): string {
  const rawType = src.source?.sourceType
  const meta = rawType ? SOURCE_CHANNEL_META[rawType.toUpperCase()] : undefined
  const channel = src.source?.channelLabel || meta?.label || `来源 ${idx + 1}`
  const conv = src.source?.conversation || src.source?.appName
  return conv ? `${channel} · ${conv}` : channel
}

function formatMergedSourceLine(src: InboxMergedSource): { badge: string; text: string } {
  const rawType = src.source?.sourceType
  const meta = rawType ? SOURCE_CHANNEL_META[rawType.toUpperCase()] : undefined
  const channel = src.source?.channelLabel || meta?.label || '消息来源'
  const place = src.source?.conversation || src.source?.appName || null
  const sender = src.sender?.trim() || null
  const sent = src.capturedAt || src.source?.sentAt ? formatShortTime(src.capturedAt || src.source?.sentAt) : null
  const parts = [channel, place, sender, sent].filter((v): v is string => Boolean(v))
  return {
    badge: meta?.badge ?? '源',
    text: parts.join(' · '),
  }
}

const typeText = computed(() => taskTypeLabel(props.item))
const reasons = computed(() => resolveReasons(props.item))
const confTip = computed(() => confidenceTooltip(props.item))
const confPercent = computed(() => `${Math.round((props.item.confidence ?? 0) * 100)}%`)
const sourceLine = computed(() => formatSourceLine(props.item))
const highlightedSource = computed(() =>
  highlightSourceText(props.item.sourceText, props.item.evidence),
)

const displaySender = computed(() => {
  const custom = props.item.senderLabel?.trim()
  if (custom) return custom
  const raw = props.item.sender?.trim()
  return raw || ''
})

const displayPlace = computed(() => {
  const custom = props.item.placeText?.trim()
  if (custom) return custom
  const matched = props.item.placeName?.trim()
  return matched || ''
})

const displayNote = computed(() => props.item.note?.trim() || '')

async function beginEdit(field: InlineFieldKey) {
  if (props.busy) return
  editingField.value = field
  if (field === 'title') draftValue.value = props.item.title
  else if (field === 'senderLabel') draftValue.value = displaySender.value
  else if (field === 'placeText') draftValue.value = displayPlace.value
  else draftValue.value = displayNote.value
  await nextTick()
  inputRef.value?.focus()
  inputRef.value?.select()
}

function cancelEdit() {
  editingField.value = null
  draftValue.value = ''
}

function commitEdit(field: InlineFieldKey) {
  if (editingField.value !== field) return
  const next = draftValue.value.trim()
  editingField.value = null

  if (field === 'title') {
    if (!next) {
      ElMessage.warning('标题不能为空')
      return
    }
    if (next === props.item.title) return
    emit('patch', props.item, { title: next })
    return
  }

  if (field === 'senderLabel') {
    if (next === displaySender.value) return
    emit('patch', props.item, next ? { senderLabel: next } : { clear: ['senderLabel'] })
    return
  }

  if (field === 'placeText') {
    if (next === displayPlace.value) return
    emit('patch', props.item, next ? { placeText: next } : { clear: ['placeText'] })
    return
  }

  if (field === 'note') {
    if (next === displayNote.value) return
    emit('patch', props.item, next ? { note: next } : { clear: ['note'] })
  }
}

function onTypeChange(nextType: string) {
  if (!nextType || nextType === props.item.type) return
  emit('patch', props.item, { type: nextType })
}

function onTimeSave(body: TaskPatchBody) {
  emit('patch', props.item, body)
}
</script>

<template>
  <article
    class="icard"
    :class="{ 'is-expanded': expanded, 'is-selected': selected }"
  >
    <!-- 卡片头部摘要：点击主体平滑展开/收起 -->
    <div
      class="icard__head"
      role="button"
      tabindex="0"
      :aria-expanded="expanded"
      @click="emit('toggleExpand', item.taskId)"
      @keydown.enter.self="emit('toggleExpand', item.taskId)"
      @keydown.space.self.prevent="emit('toggleExpand', item.taskId)"
    >
      <div class="icard__check" @click.stop>
        <el-checkbox
          v-if="canBatch"
          :model-value="selected"
          @change="emit('toggleSelect', item.taskId)"
        />
      </div>

      <div class="icard__summary">
        <div class="icard__title-line">
          <h3 class="icard__title">{{ item.title }}</h3>
          <span
            class="icard__status"
            :class="item.status === 'PENDING_CONFIRM' ? 'icard__status--pending' : 'icard__status--candidate'"
          >
            {{ TASK_STATUS_LABELS[item.status] ?? item.status }}
          </span>
          <span v-if="mergedCount > 1" class="itag itag--merged">
            合并自 {{ mergedCount }} 条来源
          </span>
          <span
            v-if="conflicts.length > 0"
            class="itag itag--conflict"
            :title="`与「${conflicts[0].title}」冲突`"
          >
            ⚠ 冲突
          </span>
        </div>
      </div>

      <div class="icard__actions" @click.stop>
        <!-- AI 优化状态与操作区：NONE/FAILED 轻量按钮 · PENDING 加载态 · DONE 极简徽章 + 还原原文 -->
        <template v-if="aiStatus === 'DONE'">
          <el-popover
            placement="bottom-end"
            :width="284"
            trigger="hover"
            :show-after="100"
            :hide-after="220"
            popper-class="ai-done-popover"
          >
            <template #reference>
              <button
                type="button"
                class="ai-badge"
                aria-label="查看 AI 优化说明或还原原文"
              >
                <span aria-hidden="true">✨</span>
                <span>已优化</span>
              </button>
            </template>
            <div class="ai-pop">
              <div class="ai-pop__head">
                <span class="ai-pop__title">✨ AI 优化说明</span>
              </div>
              <p class="ai-pop__reason">{{ aiDoneReason }}</p>
              <div v-if="item.canRestoreOriginal" class="ai-pop__foot">
                <el-button
                  size="small"
                  link
                  type="info"
                  :loading="restoring"
                  :disabled="busy"
                  @click="emit('aiRestore', item)"
                >
                  还原原文
                </el-button>
              </div>
            </div>
          </el-popover>
        </template>
        <template v-else-if="aiStatus === 'PENDING'">
          <el-button
            size="small"
            class="ai-btn-loading"
            loading
            disabled
          >
            优化中
          </el-button>
        </template>
        <template v-else-if="aiStatus === 'FAILED'">
          <el-tooltip :content="aiFailedTip" placement="top" :show-after="150">
            <button
              type="button"
              class="ai-btn ai-btn--failed"
              :disabled="busy"
              @click="emit('aiOptimize', item)"
            >
              <span aria-hidden="true">✨</span>
              <span>AI 优化</span>
            </button>
          </el-tooltip>
        </template>
        <template v-else>
          <button
            type="button"
            class="ai-btn"
            :disabled="busy"
            @click="emit('aiOptimize', item)"
          >
            <span aria-hidden="true">✨</span>
            <span>AI 优化</span>
          </button>
        </template>

        <el-button
          size="small"
          type="primary"
          :loading="busy"
          @click="emit('confirm', item)"
        >
          确认入程
        </el-button>
        <el-button
          size="small"
          :loading="busy"
          @click="emit('ignore', item)"
        >
          忽略
        </el-button>
        <button
          type="button"
          class="icard__chevron"
          :class="{ 'is-open': expanded }"
          :aria-label="expanded ? '收起详情' : '展开详情'"
          @click="emit('toggleExpand', item.taskId)"
        >
          ▾
        </button>
      </div>
    </div>

    <!-- 下方表单化展开区 -->
    <div v-if="expanded" class="icard__body">
      <!-- 拦截原因轻量提示行（原折叠态第二行收纳至此，同行保留置信度信息） -->
      <div v-if="reasons.length > 0" class="icard__reasons-bar">
        <div class="icard__reasons-list">
          <el-tooltip
            v-for="reason in reasons"
            :key="reason.code"
            :content="confTip"
            placement="top"
            :show-after="200"
          >
            <span class="itag" :class="`itag--${reason.tone}`">
              {{ reason.label }}
            </span>
          </el-tooltip>
        </div>
        <el-tooltip :content="confTip" placement="top" :show-after="200">
          <span class="icard__conf-hint">AI 置信度 {{ confPercent }}</span>
        </el-tooltip>
      </div>

      <div class="iform">
        <!-- 1. 发件人身份 -->
        <div class="iform__row">
          <span class="iform__label">发件人身份</span>
          <div class="iform__val">
            <template v-if="editingField === 'senderLabel'">
              <input
                ref="inputRef"
                v-model="draftValue"
                class="inline-input"
                maxlength="64"
                placeholder="例如：软工2班班长、助教"
                @keyup.enter="commitEdit('senderLabel')"
                @keyup.esc="cancelEdit"
                @blur="commitEdit('senderLabel')"
              />
            </template>
            <button
              v-else
              type="button"
              class="inline-trigger"
              :class="{ 'is-empty': !displaySender }"
              @click="beginEdit('senderLabel')"
            >
              {{ displaySender || '未识别，点击补充' }}
            </button>
          </div>
        </div>

        <!-- 2. 时间 -->
        <div class="iform__row">
          <span class="iform__label">时间</span>
          <div class="iform__val">
            <TimeQuickFix :item="item" :saving="busy" @save="onTimeSave" />
            <ConflictHint
              v-if="conflicts.length > 0"
              :conflicts="conflicts"
              :suggested-slots="suggestedSlots"
              :busy="busy"
              @apply-slot="(slot) => emit('applySlot', item, slot)"
            />
          </div>
        </div>

        <!-- 3. 具体内容 -->
        <div class="iform__row">
          <span class="iform__label">具体内容</span>
          <div class="iform__val iform__content">
            <div class="iform__subject">
              <template v-if="editingField === 'title'">
                <input
                  ref="inputRef"
                  v-model="draftValue"
                  class="inline-input"
                  maxlength="60"
                  placeholder="输入待办主题"
                  @keyup.enter="commitEdit('title')"
                  @keyup.esc="cancelEdit"
                  @blur="commitEdit('title')"
                />
              </template>
              <button
                v-else
                type="button"
                class="inline-trigger inline-trigger--strong"
                title="点击修改事项主题"
                @click="beginEdit('title')"
              >
                {{ item.title }}
              </button>
            </div>

            <template v-if="hasMultipleSources && activeMergedSource">
              <div class="merged-tabs" role="tablist" aria-label="合并的来源消息">
                <button
                  v-for="(src, idx) in mergedSources"
                  :key="src.messageId"
                  type="button"
                  role="tab"
                  class="merged-tab"
                  :class="{ 'is-active': idx === activeSourceIdx }"
                  :aria-selected="idx === activeSourceIdx"
                  @click="activeSourceIdx = idx"
                >
                  <span>{{ formatMergedSourceTab(src, idx) }}</span>
                  <span v-if="src.primary" class="merged-tab__tag">主</span>
                </button>
              </div>
              <blockquote v-if="activeMergedSource.sourceText" class="source-quote">
                <template v-if="activeMergedSource.primary">
                  <span
                    v-for="(seg, idx) in highlightedSource"
                    :key="idx"
                    :class="seg.kind === 'plain' ? undefined : `hl hl--${seg.kind}`"
                  >{{ seg.text }}</span>
                </template>
                <template v-else>{{ activeMergedSource.sourceText }}</template>
              </blockquote>
              <span v-else class="iform__muted">无原始消息文本</span>
            </template>
            <template v-else>
              <blockquote v-if="highlightedSource.length > 0" class="source-quote">
                <span
                  v-for="(seg, idx) in highlightedSource"
                  :key="idx"
                  :class="seg.kind === 'plain' ? undefined : `hl hl--${seg.kind}`"
                >{{ seg.text }}</span>
              </blockquote>
              <span v-else class="iform__muted">无原始消息文本</span>
            </template>
          </div>
        </div>

        <!-- 4. 地点 -->
        <div class="iform__row">
          <span class="iform__label">地点</span>
          <div class="iform__val">
            <template v-if="editingField === 'placeText'">
              <input
                ref="inputRef"
                v-model="draftValue"
                class="inline-input"
                maxlength="120"
                placeholder="教室、会议室或线上链接"
                @keyup.enter="commitEdit('placeText')"
                @keyup.esc="cancelEdit"
                @blur="commitEdit('placeText')"
              />
            </template>
            <button
              v-else
              type="button"
              class="inline-trigger"
              :class="{ 'is-empty': !displayPlace }"
              @click="beginEdit('placeText')"
            >
              {{ displayPlace || '未识别，点击补充（教室 / 线上链接）' }}
            </button>
          </div>
        </div>

        <!-- 5. 来源渠道 -->
        <div class="iform__row">
          <span class="iform__label">来源渠道</span>
          <div class="iform__val">
            <div v-if="hasMultipleSources" class="merged-source-list">
              <div
                v-for="(src, idx) in mergedSources"
                :key="src.messageId"
                class="merged-source-item"
                :class="{ 'is-active': idx === activeSourceIdx }"
                @click="activeSourceIdx = idx"
              >
                <span class="source-badge">{{ formatMergedSourceLine(src).badge }}</span>
                <span>{{ formatMergedSourceLine(src).text }}</span>
                <span v-if="src.primary" class="merged-source-item__primary">首次采集</span>
              </div>
            </div>
            <span v-else-if="sourceLine" class="source-line">
              <span class="source-badge">{{ sourceLine.badge }}</span>
              <span>{{ sourceLine.text }}</span>
            </span>
            <span v-else class="iform__muted">未识别来源</span>
          </div>
        </div>

        <!-- 6. 其他（备注、业务分类、AI 置信度与溯源链接） -->
        <div class="iform__row iform__row--other">
          <span class="iform__label">其他</span>
          <div class="iform__val">
            <div class="other-head">
              <template v-if="editingField === 'note'">
                <input
                  ref="inputRef"
                  v-model="draftValue"
                  class="inline-input"
                  maxlength="500"
                  placeholder="补充备注信息"
                  @keyup.enter="commitEdit('note')"
                  @keyup.esc="cancelEdit"
                  @blur="commitEdit('note')"
                />
              </template>
              <button
                v-else
                type="button"
                class="inline-trigger"
                :class="{ 'is-empty': !displayNote }"
                @click="beginEdit('note')"
              >
                {{ displayNote || '添加备注…' }}
              </button>

              <div class="other-head__right">
                <span class="other-type-chip" title="业务分类">{{ typeText }}</span>
                <button
                  type="button"
                  class="other-toggle"
                  @click="showOther = !showOther"
                >
                  {{ showOther ? '收起辅助信息' : '分类与解析信息 ▾' }}
                </button>
              </div>
            </div>

            <div v-if="showOther" class="other-meta">
              <div class="other-meta__item">
                <span class="other-meta__key">业务分类</span>
                <el-select
                  :model-value="item.type || 'APPOINTMENT'"
                  size="small"
                  style="width: 112px"
                  :disabled="busy"
                  @change="onTypeChange"
                >
                  <el-option
                    v-for="opt in TASK_TYPE_OPTIONS"
                    :key="opt.code"
                    :label="opt.label"
                    :value="opt.code"
                  />
                </el-select>
              </div>
              <div class="other-meta__item">
                <span class="other-meta__key">AI 解析</span>
                <span class="other-meta__text">{{ confTip }}</span>
              </div>
              <RouterLink :to="`/tasks/${item.taskId}`" class="other-meta__link">
                查看完整溯源详情 →
              </RouterLink>
            </div>
          </div>
        </div>
      </div>
    </div>
  </article>
</template>

<style scoped>
.icard {
  background: var(--paper, #ffffff);
  border: 1px solid var(--line, #e6ecea);
  border-radius: 14px;
  transition: border-color 0.16s ease, box-shadow 0.16s ease;
}

.icard:hover {
  border-color: var(--line-strong, #d5dfdc);
  box-shadow: var(--shadow-hover, 0 4px 16px rgba(15, 35, 30, 0.06));
}

.icard.is-expanded {
  border-color: var(--pine-border, #cbe5dc);
}

.icard.is-selected {
  border-color: var(--pine, #1b6b5a);
  background: #fbfefd;
}

.icard__head {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 12px 16px;
  cursor: pointer;
  outline: none;
}

.icard__head:focus-visible {
  box-shadow: var(--focus-ring, 0 0 0 3px rgba(27, 107, 90, 0.14));
  border-radius: 14px;
}

.icard__check {
  display: flex;
  align-items: center;
  flex-shrink: 0;
}

.icard__summary {
  flex: 1;
  min-width: 0;
}

.icard__title-line {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.icard__title {
  margin: 0;
  font-size: 15px;
  font-weight: 600;
  color: var(--ink, #1e293b);
  line-height: 1.4;
}

.icard__status {
  font-size: 11px;
  font-weight: 500;
  padding: 1px 7px;
  border-radius: 999px;
  flex-shrink: 0;
}

.icard__status--pending {
  background: var(--warn-soft, #fffbeb);
  color: var(--warn, #b45309);
  border: 1px solid var(--warn-border, #fde68a);
}

.icard__status--candidate {
  background: var(--neutral-soft, #f1f5f9);
  color: var(--muted, #64748b);
  border: 1px solid var(--line, #e6ecea);
}

.itag {
  display: inline-flex;
  align-items: center;
  height: 22px;
  padding: 0 8px;
  border-radius: 6px;
  font-size: 11.5px;
  line-height: 1;
  flex-shrink: 0;
}

.itag--warn {
  background: var(--warn-soft, #fffbeb);
  color: var(--warn, #b45309);
  border: 1px solid var(--warn-border, #fde68a);
}

.itag--danger {
  background: var(--danger-soft, #fef2f2);
  color: var(--danger, #dc2626);
  border: 1px solid var(--danger-border, #fecaca);
}

.itag--neutral {
  background: var(--surface, #f8fafb);
  color: var(--muted, #64748b);
  border: 1px solid var(--line, #e6ecea);
}

.itag--conflict {
  background: var(--danger-soft, #fef2f2);
  color: var(--danger, #dc2626);
  border: 1px solid var(--danger-border, #fecaca);
  font-weight: 500;
}

.itag--merged {
  background: #eff6ff;
  color: #1d4ed8;
  border: 1px solid #bfdbfe;
  font-weight: 500;
}

.merged-tabs {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.merged-tab {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  height: 26px;
  padding: 0 10px;
  border-radius: 999px;
  border: 1px solid var(--line-strong, #d5dfdc);
  background: #ffffff;
  color: var(--ink-soft, #475569);
  font-size: 12px;
  font-family: inherit;
  cursor: pointer;
}

.merged-tab.is-active {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
  font-weight: 600;
}

.merged-tab__tag {
  font-size: 10px;
  padding: 0 4px;
  border-radius: 4px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.merged-source-list {
  display: flex;
  flex-direction: column;
  gap: 4px;
}

.merged-source-item {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 8px;
  margin-left: -8px;
  border-radius: 8px;
  font-size: 12.5px;
  color: var(--ink-soft, #475569);
  cursor: pointer;
}

.merged-source-item:hover,
.merged-source-item.is-active {
  background: var(--neutral-soft, #f1f5f9);
}

.merged-source-item__primary {
  font-size: 11px;
  color: var(--pine, #1b6b5a);
}

.icard__actions {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-shrink: 0;
}

.ai-btn {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  height: 24px;
  padding: 0 9px;
  border-radius: 6px;
  border: 1px solid var(--line-strong, #d5dfdc);
  background: var(--surface, #f8fafb);
  color: var(--ink-soft, #475569);
  font-size: 12px;
  font-family: inherit;
  line-height: 1;
  cursor: pointer;
  transition: border-color 0.15s ease, background-color 0.15s ease, color 0.15s ease;
}

.ai-btn:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
}

.ai-btn:disabled {
  opacity: 0.55;
  cursor: not-allowed;
}

.ai-btn--failed {
  border-color: var(--warn-border, #fde68a);
  background: var(--warn-soft, #fffbeb);
  color: var(--warn, #b45309);
}

.ai-btn--failed:hover:not(:disabled) {
  border-color: #f59e0b;
  background: #fef3c7;
  color: #92400e;
}

.ai-btn-loading {
  background: var(--surface, #f8fafb) !important;
  border-color: var(--line, #e6ecea) !important;
  color: var(--muted, #64748b) !important;
}

.ai-badge {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  height: 24px;
  padding: 0 9px;
  border-radius: 999px;
  border: 1px solid var(--pine-border, #cbe5dc);
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-size: 11.5px;
  font-weight: 500;
  font-family: inherit;
  cursor: pointer;
  transition: background-color 0.15s ease, border-color 0.15s ease;
}

.ai-badge:hover {
  border-color: var(--pine, #1b6b5a);
  background: #e1f1ec;
}

.ai-pop__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  margin-bottom: 6px;
}

.ai-pop__title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.ai-pop__reason {
  margin: 0;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--ink-soft, #475569);
  word-break: break-word;
}

.ai-pop__foot {
  margin-top: 8px;
  padding-top: 6px;
  border-top: 1px solid var(--line, #e6ecea);
  display: flex;
  justify-content: flex-end;
}

.icard__chevron {
  width: 28px;
  height: 28px;
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  color: var(--muted, #64748b);
  font-size: 13px;
  cursor: pointer;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  transition: transform 0.16s ease, background-color 0.15s ease;
}

.icard__chevron:hover {
  background: var(--neutral-soft, #f1f5f9);
  color: var(--ink, #1e293b);
}

.icard__chevron.is-open {
  transform: rotate(180deg);
}

/* 展开区：轻量键值对表单 */
.icard__body {
  padding: 10px 18px 16px 46px;
  border-top: 1px solid var(--line, #e6ecea);
  background: #fcfdfd;
  border-radius: 0 0 14px 14px;
}

.icard__reasons-bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
  padding: 7px 10px;
  margin-bottom: 4px;
  border-radius: 9px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
}

.icard__reasons-list {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 6px;
}

.icard__conf-hint {
  font-size: 11.5px;
  color: var(--subtle, #94a3b8);
  cursor: help;
  flex-shrink: 0;
}

.iform {
  display: flex;
  flex-direction: column;
}

.iform__row {
  display: grid;
  grid-template-columns: 88px minmax(0, 1fr);
  gap: 12px;
  align-items: start;
  padding: 10px 0;
  border-bottom: 1px dashed #eef3f1;
}

.iform__row:last-child {
  border-bottom: none;
  padding-bottom: 2px;
}

.iform__label {
  font-size: 12.5px;
  color: var(--muted, #64748b);
  line-height: 28px;
  user-select: none;
}

.iform__val {
  min-width: 0;
  font-size: 13px;
  color: var(--ink, #1e293b);
  line-height: 1.5;
}

.iform__content {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.inline-trigger {
  border: 1px solid transparent;
  border-radius: 8px;
  background: transparent;
  padding: 4px 8px;
  margin-left: -8px;
  font-size: 13px;
  font-family: inherit;
  color: var(--ink, #1e293b);
  text-align: left;
  cursor: text;
  transition: background-color 0.14s ease, border-color 0.14s ease;
}

.inline-trigger:hover {
  background: var(--neutral-soft, #f1f5f9);
  border-color: var(--line, #e6ecea);
}

.inline-trigger--strong {
  font-weight: 600;
}

.inline-trigger.is-empty {
  color: var(--subtle, #94a3b8);
}

.inline-input {
  width: 100%;
  max-width: 420px;
  height: 30px;
  padding: 0 10px;
  border: 1px solid var(--pine, #1b6b5a);
  border-radius: 8px;
  background: #ffffff;
  font-size: 13px;
  font-family: inherit;
  color: var(--ink, #1e293b);
  outline: none;
  box-shadow: var(--focus-ring, 0 0 0 3px rgba(27, 107, 90, 0.14));
}

.source-quote {
  margin: 0;
  padding: 8px 12px;
  border-left: 2.5px solid var(--pine-border, #cbe5dc);
  border-radius: 0 8px 8px 0;
  background: var(--surface, #f8fafb);
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--ink-soft, #475569);
  white-space: pre-wrap;
  word-break: break-word;
}

.hl {
  padding: 1px 4px;
  border-radius: 4px;
}

.hl--time {
  background: #fef3c7;
  color: #92400e;
}

.hl--place {
  background: #e0f2fe;
  color: #075985;
}

.hl--event {
  background: var(--pine-soft, #edf6f3);
  color: var(--pine-deep, #145346);
}

.source-line {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  line-height: 28px;
  color: var(--ink-soft, #475569);
}

.source-badge {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 24px;
  height: 20px;
  padding: 0 5px;
  border-radius: 6px;
  background: var(--pine-soft, #edf6f3);
  color: var(--pine, #1b6b5a);
  font-size: 11px;
  font-weight: 600;
}

.iform__muted {
  color: var(--subtle, #94a3b8);
  line-height: 28px;
}

.other-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  flex-wrap: wrap;
}

.other-head__right {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.other-type-chip {
  display: inline-flex;
  align-items: center;
  height: 20px;
  padding: 0 7px;
  border-radius: 6px;
  background: var(--neutral-soft, #f1f5f9);
  color: var(--muted, #64748b);
  font-size: 11.5px;
}

.other-toggle {
  border: none;
  background: transparent;
  padding: 2px 6px;
  font-size: 12px;
  font-family: inherit;
  color: var(--muted, #64748b);
  cursor: pointer;
}

.other-toggle:hover {
  color: var(--pine, #1b6b5a);
}

.other-meta {
  margin-top: 8px;
  padding: 10px 12px;
  border-radius: 10px;
  background: var(--surface, #f8fafb);
  border: 1px solid var(--line, #e6ecea);
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 14px;
  font-size: 12px;
}

.other-meta__item {
  display: inline-flex;
  align-items: center;
  gap: 8px;
}

.other-meta__key {
  color: var(--muted, #64748b);
}

.other-meta__text {
  color: var(--ink-soft, #475569);
}

.other-meta__link {
  margin-left: auto;
  color: var(--pine, #1b6b5a);
  text-decoration: none;
  font-weight: 500;
}

.other-meta__link:hover {
  text-decoration: underline;
}

@media (max-width: 720px) {
  .icard__head {
    flex-wrap: wrap;
  }

  .icard__actions {
    width: 100%;
    justify-content: flex-end;
  }

  .icard__body {
    padding-left: 16px;
  }

  .iform__row {
    grid-template-columns: 1fr;
    gap: 4px;
  }

  .iform__label {
    line-height: 1.4;
  }
}
</style>
