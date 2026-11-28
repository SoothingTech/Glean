<script setup lang="ts">
import { onMounted, ref } from 'vue'
import { useRouter } from 'vue-router'
import { showConfirmDialog, showToast } from 'vant'
import { deleteFragment, fetchIngestStats, listFragments } from '@glean/shared/api/ingest'
import { notifyError } from '@glean/shared/api/http'
import { SOURCE_TYPE_META } from '@glean/shared/constants/enums'
import { isImageFragment } from '@glean/shared/utils/attachments'
import type { IngestStatsView, MessageFragment, SourceType } from '@glean/shared/types/api'
import FragmentGallery from '@/components/FragmentGallery.vue'

const router = useRouter()

const activeSubTab = ref<'fragments' | 'tasks'>('fragments')
const sourceFilter = ref<SourceType | ''>('')
const fragments = ref<MessageFragment[]>([])
const stats = ref<IngestStatsView | null>(null)
const nextCursor = ref<string | null>(null)
const loading = ref(true)
const refreshing = ref(false)
const loadingMore = ref(false)

interface DemoTaskItem {
  id: string
  title: string
  typeLabel: string
  confidence: number
  deadline: string
  sourceText: string
  status: 'PENDING_CONFIRM' | 'CONFIRMED'
}

const demoTasks = ref<DemoTaskItem[]>([
  {
    id: 'demo-t-1',
    title: '前往南区菜鸟驿站取快递（取件码 8-2-1234）',
    typeLabel: '取件',
    confidence: 0.94,
    deadline: '今天 18:00 前',
    sourceText: '周五下午三点前到菜鸟驿站取下快递，取件码 8-2-1234',
    status: 'PENDING_CONFIRM',
  },
  {
    id: 'demo-t-2',
    title: '缴纳宿舍 3 栋电费 50 元',
    typeLabel: '缴费',
    confidence: 0.89,
    deadline: '本周五前',
    sourceText: '本周五前交宿舍 3 栋电费 50 元，逾期断电',
    status: 'PENDING_CONFIRM',
  },
  {
    id: 'demo-t-3',
    title: '中心图书馆归还《操作系统概念》',
    typeLabel: '归还',
    confidence: 0.82,
    deadline: '明天 17:00 前',
    sourceText: '借阅到期提醒：请于明天 17:00 前到中心图书馆归还《操作系统概念》',
    status: 'CONFIRMED',
  },
])

const sourceOptions: Array<{ value: SourceType | ''; label: string }> = [
  { value: '', label: '全部来源' },
  { value: 'MANUAL', label: '手动' },
  { value: 'NOTIFY', label: '通知' },
  { value: 'QQ', label: 'QQ' },
  { value: 'WECHAT', label: '微信' },
]

function sourceLabel(sourceId: SourceType): string {
  return SOURCE_TYPE_META[sourceId]?.label ?? sourceId
}

function matchedKeywordsOf(item: MessageFragment): string[] {
  const kw = item.metadata?.matchedKeywords
  return Array.isArray(kw) ? kw.map(String) : []
}

function formatTime(iso: string): string {
  return new Date(iso).toLocaleString('zh-CN', {
    month: '2-digit',
    day: '2-digit',
    hour: '2-digit',
    minute: '2-digit',
  })
}

async function loadAll(reset = true) {
  if (reset) {
    loading.value = true
  } else {
    loadingMore.value = true
  }
  try {
    const [page, statsRes] = await Promise.all([
      listFragments({
        sourceId: sourceFilter.value,
        cursor: reset ? undefined : (nextCursor.value ?? undefined),
        limit: 15,
      }),
      reset ? fetchIngestStats() : Promise.resolve(stats.value),
    ])
    fragments.value = reset ? page.items : [...fragments.value, ...page.items]
    nextCursor.value = page.nextCursor
    if (statsRes) stats.value = statsRes
  } catch (error) {
    notifyError(error)
  } finally {
    loading.value = false
    refreshing.value = false
    loadingMore.value = false
  }
}

function selectSource(val: SourceType | '') {
  sourceFilter.value = val
  void loadAll(true)
}

async function handleDelete(item: MessageFragment) {
  try {
    await showConfirmDialog({
      title: '删除消息片段',
      message: '确认删除该已采集片段吗？若存在加密附件将同步清理。',
      confirmButtonText: '删除',
      confirmButtonColor: '#a33a2c',
    })
  } catch {
    return
  }
  try {
    await deleteFragment(item.id)
    showToast('已删除')
    await loadAll(true)
  } catch (error) {
    notifyError(error)
  }
}

function confirmDemoTask(task: DemoTaskItem) {
  task.status = 'CONFIRMED'
  showToast('演示：已确认入库待办，可到「日程」查看排程效果')
}

onMounted(() => loadAll(true))
</script>

<template>
  <div class="glean-page">
    <van-tabs v-model:active="activeSubTab" sticky offset-top="46" shrink>
      <van-tab name="fragments" title="已采集片段">
        <div class="inbox-wrap">
          <div v-if="stats" class="stats-grid">
            <div class="stats-box">
              <div class="stats-box__num">{{ stats.totalFragments }}</div>
              <div class="stats-box__label">累计采集</div>
            </div>
            <div class="stats-box">
              <div class="stats-box__num stats-box__num--pine">{{ stats.acceptedFragments }}</div>
              <div class="stats-box__label">命中待办</div>
            </div>
            <div class="stats-box">
              <div class="stats-box__num">{{ stats.prefilterDroppedFragments }}</div>
              <div class="stats-box__label">闲聊过滤</div>
            </div>
          </div>

          <div class="filter-row">
            <button
              v-for="opt in sourceOptions"
              :key="opt.value || 'ALL'"
              type="button"
              class="filter-pill"
              :class="{ 'is-active': sourceFilter === opt.value }"
              @click="selectSource(opt.value)"
            >
              {{ opt.label }}
            </button>
          </div>

          <van-pull-refresh v-model="refreshing" @refresh="loadAll(true)">
            <van-empty
              v-if="!loading && fragments.length === 0"
              description="暂无采集片段，去「投递」或开启通知监听试试"
            >
              <van-button round type="primary" size="small" @click="router.push('/ingest')">
                去手动投递
              </van-button>
            </van-empty>

            <div v-else class="frag-list">
              <article v-for="item in fragments" :key="item.id" class="glean-card frag-card">
                <div class="glean-card__head">
                  <div class="frag-badges">
                    <span class="glean-chip glean-chip--pine">{{ sourceLabel(item.sourceId) }}</span>
                    <span
                      class="glean-chip"
                      :class="item.prefiltered ? 'glean-chip--pine' : 'glean-chip--muted'"
                    >
                      {{ item.prefiltered ? '已放行待办' : '规则已过滤' }}
                    </span>
                  </div>
                  <span class="frag-time">{{ formatTime(item.capturedAt) }}</span>
                </div>

                <p class="frag-text">{{ item.text }}</p>

                <FragmentGallery v-if="isImageFragment(item)" :fragment="item" />

                <div v-if="matchedKeywordsOf(item).length > 0" class="frag-kws">
                  <span v-for="kw in matchedKeywordsOf(item)" :key="kw" class="kw-tag">
                    {{ kw }}
                  </span>
                </div>

                <div class="frag-foot">
                  <span class="frag-meta">
                    <template v-if="item.senderId">发送者：{{ item.senderId }}</template>
                    <template v-else-if="item.conversationId">来源：{{ item.conversationId }}</template>
                    <template v-else>ID {{ item.id.slice(0, 8) }}</template>
                  </span>
                  <button type="button" class="frag-del" @click="handleDelete(item)">删除</button>
                </div>
              </article>
            </div>
          </van-pull-refresh>

          <div v-if="nextCursor" class="load-more">
            <van-button plain size="small" :loading="loadingMore" @click="loadAll(false)">
              加载更多历史片段
            </van-button>
          </div>
        </div>
      </van-tab>

      <van-tab name="tasks" title="待确认任务">
        <div class="inbox-wrap">
          <div class="glean-demo-banner">
            <span>任务抽取与状态机模块（glean-task）开发中 · 以下为演示预览视图</span>
            <span class="glean-chip glean-chip--warn">演示视图</span>
          </div>

          <article v-for="task in demoTasks" :key="task.id" class="glean-card">
            <div class="glean-card__head">
              <div class="frag-badges">
                <span class="glean-chip glean-chip--pine">{{ task.typeLabel }}</span>
                <span class="glean-chip">置信度 {{ task.confidence.toFixed(2) }}</span>
              </div>
              <span
                class="glean-chip"
                :class="task.status === 'CONFIRMED' ? 'glean-chip--pine' : 'glean-chip--warn'"
              >
                {{ task.status === 'CONFIRMED' ? '已确认' : '待确认' }}
              </span>
            </div>

            <h3 class="demo-task-title">{{ task.title }}</h3>
            <p class="glean-card__sub">截止时间：{{ task.deadline }}</p>
            <div class="demo-task-src">原文片段：{{ task.sourceText }}</div>

            <div v-if="task.status === 'PENDING_CONFIRM'" class="demo-task-actions">
              <van-button size="small" plain @click="showToast('演示：请在正式版中微调时间窗口')">
                微调字段
              </van-button>
              <van-button size="small" type="primary" @click="confirmDemoTask(task)">
                确认入库
              </van-button>
            </div>
          </article>
        </div>
      </van-tab>
    </van-tabs>
  </div>
</template>

<style scoped>
.inbox-wrap {
  padding-top: 12px;
}

.stats-grid {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-bottom: 12px;
}

.stats-box {
  background: var(--paper);
  border: 1px solid var(--line);
  border-radius: 10px;
  padding: 10px 8px;
  text-align: center;
}

.stats-box__num {
  font-family: var(--font-display);
  font-size: 20px;
  color: var(--ink);
  line-height: 1.2;
}

.stats-box__num--pine {
  color: var(--pine);
}

.stats-box__label {
  margin-top: 2px;
  font-size: 11px;
  color: var(--muted);
}

.filter-row {
  display: flex;
  gap: 8px;
  overflow-x: auto;
  padding-bottom: 10px;
}

.filter-pill {
  flex-shrink: 0;
  padding: 5px 12px;
  border-radius: 999px;
  border: 1px solid var(--line-strong);
  background: var(--paper);
  color: var(--ink-soft);
  font-size: 12px;
  cursor: pointer;
}

.filter-pill.is-active {
  border-color: var(--pine);
  background: var(--pine-wash);
  color: var(--pine);
  font-weight: 600;
}

.frag-badges {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
}

.frag-time {
  font-size: 11px;
  color: var(--muted);
}

.frag-text {
  margin-top: 10px;
  font-size: 14px;
  color: var(--ink);
  white-space: pre-wrap;
  word-break: break-word;
}

.frag-kws {
  display: flex;
  flex-wrap: wrap;
  gap: 6px;
  margin-top: 8px;
}

.kw-tag {
  padding: 1px 7px;
  border: 1px solid var(--line-strong);
  border-radius: 4px;
  font-size: 11px;
  color: var(--pine);
  background: var(--surface);
}

.frag-foot {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px solid var(--line);
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 12px;
  color: var(--muted);
}

.frag-del {
  border: 0;
  background: transparent;
  color: var(--danger);
  font-size: 12px;
  padding: 2px 6px;
  cursor: pointer;
}

.load-more {
  margin-top: 14px;
  text-align: center;
}

.demo-task-title {
  margin-top: 8px;
  font-size: 15px;
  font-weight: 600;
  color: var(--ink);
}

.demo-task-src {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--surface);
  font-size: 12px;
  color: var(--ink-soft);
}

.demo-task-actions {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 10px;
}
</style>
