<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, onMounted, reactive, ref, watch } from 'vue'
import { useRoute } from 'vue-router'
import { ElMessage, ElMessageBox } from 'element-plus'
import { fetchConsent, updateConsent } from '@/api/account'
import { notifyError } from '@/api/http'
import { useFilteredAudit } from '@/composables/useFilteredAudit'
import { CONSENT_LEVEL_LABELS } from '@/constants/enums'
import { useAuthStore } from '@/stores/auth'
import { useAutoScheduleStore } from '@/stores/autoSchedule'
import { formatDateTime } from '@/utils/format'
import { AUTO_SCHEDULE_MODES, getAutoScheduleMeta } from '@/utils/inboxLabels'
import type { AuditItem, AutoScheduleMode, ConsentLevel, ConsentView } from '@/types/api'

const auth = useAuthStore()
const autoSchedule = useAutoScheduleStore()
const route = useRoute()
const autoScheduleCardRef = ref<HTMLElement | null>(null)
const highlightAutoCard = ref(false)

const levels: Array<{ code: ConsentLevel; order: number; name: string; desc: string }> = [
  { code: 'L0', order: 0, name: '关闭', desc: '不采集任何来源，已有任务保留' },
  { code: 'L1', order: 1, name: '手动投递', desc: '文本粘贴、截图识别（默认存图）与语音转写' },
  { code: 'L2', order: 2, name: '机器人会话', desc: 'L1 加 QQ / 微信的群与单聊' },
  { code: 'L3', order: 3, name: '通知感知', desc: 'L2 加白名单应用的通知' },
]

const selected = ref<ConsentLevel>('L1')
const current = ref<ConsentLevel>('L1')
const loading = ref(true)
const saving = ref(false)
const updatedAt = ref<string | null>(null)

const highlightedLevel = ref<ConsentLevel | null>(null)
const levelRefs = ref<Partial<Record<ConsentLevel, HTMLButtonElement | null>>>({})
let highlightTimer: number | undefined

const scope = reactive({
  notifyApps: [] as string[],
  qqGroups: [] as string[],
  quietHours: ['23:00', '07:00'] as string[],
})

const {
  items: auditItems,
  cursor: auditCursor,
  loading: auditLoading,
  loadingMore: auditLoadingMore,
  load: loadConsentAudit,
} = useFilteredAudit(['consent.update'], 10)

const selectedOrder = computed(
  () => levels.find((l) => l.code === selected.value)?.order ?? 1,
)

function setLevelRef(code: ConsentLevel, el: unknown) {
  levelRefs.value[code] = el as HTMLButtonElement | null
}

function isIncludedLevel(order: number): boolean {
  return selectedOrder.value > 0 && order > 0 && order < selectedOrder.value
}

function levelStateText(code: ConsentLevel, order: number): string {
  if (selected.value === code) return '当前选中'
  if (isIncludedLevel(order)) return '已自动包含'
  if (code === 'L0') return '停用档位'
  return '未开启'
}

function applyView(data: ConsentView) {
  current.value = data.level
  selected.value = data.level
  updatedAt.value = data.updatedAt
  const apps = data.scope?.notifyApps
  const groups = data.scope?.qqGroups
  const quiet = data.scope?.quietHours
  scope.notifyApps = Array.isArray(apps) ? (apps as string[]) : []
  scope.qqGroups = Array.isArray(groups) ? (groups as string[]) : []
  scope.quietHours =
    Array.isArray(quiet) && quiet.length === 2 ? (quiet as string[]) : ['23:00', '07:00']
  autoSchedule.syncFromConsent(data.scope?.autoScheduleMode, data.updatedAt)
}

async function selectAutoMode(code: AutoScheduleMode) {
  if (autoSchedule.saving || code === autoSchedule.mode) return
  try {
    await autoSchedule.setMode(code)
    ElMessage.success(`自动入程已切换为「${getAutoScheduleMeta(code).name}」`)
  } catch (error) {
    notifyError(error)
  }
}

async function load() {
  loading.value = true
  try {
    applyView(await fetchConsent())
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
  }
}

async function save() {
  saving.value = true
  try {
    const result = await updateConsent(
      selected.value,
      {
        notifyApps: scope.notifyApps,
        qqGroups: scope.qqGroups,
        quietHours: scope.quietHours,
        autoScheduleMode: autoSchedule.mode,
      },
      crypto.randomUUID(),
    )
    await Promise.all([load(), loadConsentAudit(true)])
    await auth.refreshLevel(result.level)

    if (result.revoked.groups > 0 || result.revoked.apps > 0) {
      await ElMessageBox.alert(
        `将断开 ${result.revoked.groups} 个群、停止 ${result.revoked.apps} 个应用的通知。`,
        `已调整为 ${result.level}`,
        { confirmButtonText: '知道了' },
      )
    } else {
      ElMessage.success(`已调整为 ${result.level}`)
    }
  } catch (error) {
    notifyError(error)
  } finally {
    saving.value = false
  }
}

function triggerTargetHighlight(rawTarget: unknown) {
  if (typeof rawTarget !== 'string') return
  const normalized = rawTarget.toUpperCase() as ConsentLevel
  if (!levels.some((l) => l.code === normalized)) return

  void nextTick(() => {
    const el = levelRefs.value[normalized]
    el?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    highlightedLevel.value = normalized
    window.clearTimeout(highlightTimer)
    highlightTimer = window.setTimeout(() => {
      if (highlightedLevel.value === normalized) {
        highlightedLevel.value = null
      }
    }, 2800)
  })
}

function formatAuditTitle(item: AuditItem): string {
  const from = item.payload?.fromLevel as string | undefined
  const to = item.payload?.toLevel as string | undefined
  if (from && to && from !== to) {
    return `授权级别调整：${from} → ${to}`
  }
  if (to) {
    return `更新采集范围与权限配置（${to}）`
  }
  return '权限配置变更'
}

function formatAuditDetail(item: AuditItem): string {
  const parts: string[] = []
  const lowering = Boolean(item.payload?.lowering)
  const revokedGroups = Number(item.payload?.revokedGroups ?? 0)
  const revokedApps = Number(item.payload?.revokedApps ?? 0)
  if (lowering && !revokedGroups && !revokedApps) {
    parts.push('降级立即生效')
  }
  if (revokedGroups > 0 || revokedApps > 0) {
    parts.push(`断开 ${revokedGroups} 个群、停止 ${revokedApps} 个应用通知`)
  }
  return parts.join(' · ')
}

watch(
  () => route.query.target,
  (target) => {
    if (target) triggerTargetHighlight(target)
  },
)

onMounted(async () => {
  if (route.query.target) {
    triggerTargetHighlight(route.query.target)
  }
  await Promise.all([load(), loadConsentAudit(true)])
  if (route.hash === '#auto-schedule') {
    await nextTick()
    autoScheduleCardRef.value?.scrollIntoView({ behavior: 'smooth', block: 'center' })
    highlightAutoCard.value = true
    window.setTimeout(() => {
      highlightAutoCard.value = false
    }, 2400)
  }
})

onBeforeUnmount(() => {
  window.clearTimeout(highlightTimer)
})
</script>

<template>
  <section>
    <!-- 页头区 -->
    <header class="page-head">
      <div>
        <h1 class="page-head__title">权限控制</h1>
        <p class="page-head__sub">
          采用累进授权规则：选择高级别会自动包含所有低级别能力；降级授权将立即切断对应采集通道并清空缓存白名单。
        </p>
      </div>
      <div class="page-head__extra">
        <span class="pill pill--brand">
          <span class="pill__dot" />
          当前 {{ current }} · {{ CONSENT_LEVEL_LABELS[current] ?? '' }}
        </span>
        <span v-if="updatedAt" class="field-hint mono">
          更新于 {{ formatDateTime(updatedAt) }}
        </span>
      </div>
    </header>

    <!-- 累进式权限选择器（L0–L3） -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">授权级别（L0 – L3）</h2>
          <p class="g-card__sub">点击下方任意阶梯切换目标权限，保存后即时生效</p>
        </div>
      </div>

      <div class="level-ladder" role="radiogroup" aria-label="授权级别">
        <button
          v-for="item in levels"
          :key="item.code"
          :ref="(el) => setLevelRef(item.code, el)"
          type="button"
          class="level-step"
          :class="{
            'is-selected': selected === item.code,
            'is-included': isIncludedLevel(item.order),
            'is-highlighted': highlightedLevel === item.code,
          }"
          role="radio"
          :aria-checked="selected === item.code"
          @click="selected = item.code"
        >
          <span class="level-step__rail" aria-hidden="true">
            <span class="level-step__node" />
          </span>

          <span class="level-step__code">{{ item.code }}</span>

          <span>
            <span class="level-step__title">{{ item.name }}</span>
            <span class="level-step__desc" style="display: block">{{ item.desc }}</span>
          </span>

          <span class="level-step__status">
            <span v-if="highlightedLevel === item.code && selected !== item.code" class="pill pill--warn">
              需开启此级别
            </span>
            <span
              class="pill"
              :class="{
                'pill--brand': selected === item.code || isIncludedLevel(item.order),
              }"
            >
              {{ levelStateText(item.code, item.order) }}
            </span>
          </span>
        </button>
      </div>
    </div>

    <!-- 自动入程规则（与待办收件箱实时同步） -->
    <div
      id="auto-schedule"
      ref="autoScheduleCardRef"
      class="g-card"
      :class="{ 'is-highlight-card': highlightAutoCard }"
    >
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">自动入程规则</h2>
          <p class="g-card__sub">
            控制 AI 自动写入日程与拦入待办收件箱的边界，与「待办收件箱」顶部入口实时同步
          </p>
        </div>
        <span class="pill pill--brand">
          <span class="pill__dot" />
          当前：{{ getAutoScheduleMeta(autoSchedule.mode).name }}
        </span>
      </div>

      <div class="auto-mode-grid" role="radiogroup" aria-label="自动入程档位">
        <button
          v-for="item in AUTO_SCHEDULE_MODES"
          :key="item.code"
          type="button"
          class="auto-mode-card"
          :class="{ 'is-active': autoSchedule.mode === item.code }"
          :disabled="autoSchedule.saving"
          role="radio"
          :aria-checked="autoSchedule.mode === item.code"
          @click="selectAutoMode(item.code)"
        >
          <div class="auto-mode-card__top">
            <span class="auto-mode-card__dot" aria-hidden="true" />
            <span class="auto-mode-card__name">{{ item.name }}</span>
            <span v-if="item.recommended" class="auto-mode-card__rec">推荐</span>
          </div>
          <p class="auto-mode-card__desc">{{ item.desc }}</p>
        </button>
      </div>
    </div>

    <!-- 采集范围与免打扰 -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">采集范围与免打扰</h2>
          <p class="g-card__sub">留空表示不限制对应来源，保存后立即生效</p>
        </div>
      </div>

      <div class="stack field-grid-2">
        <div>
          <label class="input-label">通知应用包名</label>
          <el-select
            v-model="scope.notifyApps"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="输入包名后回车，例如 com.tencent.mm"
            style="width: 100%"
          />
        </div>

        <div>
          <label class="input-label">群聊白名单</label>
          <el-select
            v-model="scope.qqGroups"
            multiple
            filterable
            allow-create
            default-first-option
            placeholder="输入群号后回车"
            style="width: 100%"
          />
        </div>
      </div>

      <div class="dnd-row">
        <div>
          <div style="font-size: 13px; font-weight: 500; color: var(--ink)">免打扰时段</div>
          <div class="field-hint">静默区间内暂缓即时推送，保留数据待次日处理</div>
        </div>
        <div class="dnd-controls">
          <el-time-select
            v-model="scope.quietHours[0]"
            start="00:00"
            step="00:30"
            end="23:30"
            placeholder="开始"
            style="width: 120px"
          />
          <span style="color: var(--muted)">至</span>
          <el-time-select
            v-model="scope.quietHours[1]"
            start="00:00"
            step="00:30"
            end="23:30"
            placeholder="结束"
            style="width: 120px"
          />
        </div>
      </div>

      <div class="actions" style="padding-top: 16px; border-top: 1px solid var(--line)">
        <el-button type="primary" :loading="saving" :disabled="loading" @click="save">
          保存授权
        </el-button>
        <span class="field-hint">保存时会做幂等校验，重复提交不会重复生效</span>
      </div>
    </div>

    <!-- 权限变更记录 -->
    <div class="g-card">
      <div class="g-card__head">
        <div>
          <h2 class="g-card__title">权限变更记录</h2>
          <p class="g-card__sub">按时间倒序记录授权级别与采集范围调整</p>
        </div>
        <span class="field-hint mono">共 {{ auditItems.length }} 条记录</span>
      </div>

      <el-empty
        v-if="!auditLoading && auditItems.length === 0"
        description="暂无权限变更记录"
      />

      <ul v-else class="audit-list">
        <li v-for="item in auditItems" :key="item.id" class="audit-row">
          <span
            class="audit-row__dot"
            :class="{ 'audit-row__dot--warn': Boolean(item.payload?.lowering) }"
          />
          <span class="audit-row__time">{{ formatDateTime(item.createdAt) }}</span>
          <div class="audit-row__body">
            <span class="audit-row__title">{{ formatAuditTitle(item) }}</span>
            <span v-if="formatAuditDetail(item)" class="audit-row__detail">
              {{ formatAuditDetail(item) }}
            </span>
          </div>
          <span class="audit-row__code">{{ item.action }}</span>
        </li>
      </ul>

      <div v-if="auditCursor" class="actions">
        <el-button :loading="auditLoadingMore" @click="loadConsentAudit(false)">
          加载更多
        </el-button>
      </div>
    </div>
  </section>
</template>

<style scoped>
.is-highlight-card {
  border-color: var(--pine, #1b6b5a);
  box-shadow: 0 0 0 3px rgba(27, 107, 90, 0.14);
  transition: box-shadow 0.3s ease, border-color 0.3s ease;
}

.auto-mode-grid {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.auto-mode-card {
  text-align: left;
  padding: 14px 16px;
  border-radius: 12px;
  border: 1px solid var(--line, #e6ecea);
  background: var(--surface, #f8fafb);
  cursor: pointer;
  font-family: inherit;
  transition: border-color 0.15s ease, background-color 0.15s ease;
}

.auto-mode-card:hover:not(:disabled) {
  border-color: var(--pine-border, #cbe5dc);
  background: #ffffff;
}

.auto-mode-card.is-active {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine-soft, #edf6f3);
}

.auto-mode-card:disabled {
  opacity: 0.65;
  cursor: wait;
}

.auto-mode-card__top {
  display: flex;
  align-items: center;
  gap: 8px;
}

.auto-mode-card__dot {
  width: 13px;
  height: 13px;
  border-radius: 50%;
  border: 1.5px solid var(--line-strong, #d5dfdc);
  background: #ffffff;
  flex-shrink: 0;
}

.auto-mode-card.is-active .auto-mode-card__dot {
  border-color: var(--pine, #1b6b5a);
  background: var(--pine, #1b6b5a);
  box-shadow: inset 0 0 0 2.5px #ffffff;
}

.auto-mode-card__name {
  font-size: 14px;
  font-weight: 600;
  color: var(--ink, #1e293b);
}

.auto-mode-card__rec {
  font-size: 11px;
  font-weight: 500;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--pine, #1b6b5a);
  color: #ffffff;
}

.auto-mode-card__desc {
  margin: 8px 0 0 21px;
  font-size: 12.5px;
  line-height: 1.55;
  color: var(--ink-soft, #475569);
}

@media (max-width: 900px) {
  .auto-mode-grid {
    grid-template-columns: 1fr;
  }
}
</style>
