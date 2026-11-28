<script setup lang="ts">
import { computed, ref } from 'vue'
import { showToast } from 'vant'

interface ScheduleBlock {
  id: string
  day: 'today' | 'tomorrow' | 'week'
  start: string
  end: string
  title: string
  typeLabel: string
  place: string
  reason: string
  solver: 'CP_SAT' | 'GREEDY'
  done: boolean
}

const activeDay = ref<'today' | 'tomorrow' | 'week'>('today')

const scheduleItems = ref<ScheduleBlock[]>([
  {
    id: 'p-101',
    day: 'today',
    start: '16:40',
    end: '16:50',
    title: '南区菜鸟驿站取快递（8-2-1234）',
    typeLabel: '取件',
    place: '南区菜鸟驿站',
    reason: '16:30 教学楼下课顺路经过，驿站 17:00 前取件高峰错峰',
    solver: 'CP_SAT',
    done: false,
  },
  {
    id: 'p-102',
    day: 'today',
    start: '19:30',
    end: '19:40',
    title: '缴纳宿舍 3 栋电费 50 元',
    typeLabel: '缴费',
    place: '线上办理',
    reason: '晚间自习前完成线上缴费，避免周五逾期断电',
    solver: 'CP_SAT',
    done: false,
  },
  {
    id: 'p-103',
    day: 'tomorrow',
    start: '12:15',
    end: '12:30',
    title: '中心图书馆归还《操作系统概念》',
    typeLabel: '归还',
    place: '中心图书馆一层自助机',
    reason: '午饭后顺路经图书馆门前，距 17:00 截止留足余量',
    solver: 'CP_SAT',
    done: false,
  },
  {
    id: 'p-104',
    day: 'week',
    start: '周一 08:30',
    end: '周一 09:00',
    title: '校医院入学复查预约签到',
    typeLabel: '预约',
    place: '校医院门诊楼',
    reason: '早课前空闲时段优先安排校内窗口办理',
    solver: 'GREEDY',
    done: false,
  },
])

const visibleList = computed(() =>
  scheduleItems.value.filter((item) => item.day === activeDay.value),
)

function toggleDone(item: ScheduleBlock) {
  item.done = !item.done
  showToast(item.done ? '演示：已标记完成（后续将同步 TaskClosed 事件）' : '演示：已恢复为待办')
}
</script>

<template>
  <div class="glean-page">
    <div class="glean-demo-banner">
      <span>约束排程与日历模块（glean-plan / view）开发中 · 当前为演示视图</span>
      <span class="glean-chip glean-chip--warn">预览</span>
    </div>

    <div class="day-switch">
      <button
        type="button"
        class="day-btn"
        :class="{ 'is-active': activeDay === 'today' }"
        @click="activeDay = 'today'"
      >
        今天
      </button>
      <button
        type="button"
        class="day-btn"
        :class="{ 'is-active': activeDay === 'tomorrow' }"
        @click="activeDay = 'tomorrow'"
      >
        明天
      </button>
      <button
        type="button"
        class="day-btn"
        :class="{ 'is-active': activeDay === 'week' }"
        @click="activeDay = 'week'"
      >
        本周待办
      </button>
    </div>

    <div class="timeline">
      <article
        v-for="item in visibleList"
        :key="item.id"
        class="glean-card schedule-card"
        :class="{ 'is-done': item.done }"
      >
        <div class="glean-card__head">
          <div class="schedule-time">{{ item.start }} – {{ item.end }}</div>
          <div class="schedule-tags">
            <span class="glean-chip glean-chip--pine">{{ item.typeLabel }}</span>
            <span class="glean-chip glean-mono">{{ item.solver }}</span>
          </div>
        </div>

        <h3 class="schedule-title">{{ item.title }}</h3>
        <div class="schedule-place">
          <van-icon name="location-o" />
          <span>{{ item.place }}</span>
        </div>
        <p class="schedule-reason">排程理由：{{ item.reason }}</p>

        <div class="schedule-foot">
          <van-button
            size="small"
            plain
            :type="item.done ? 'default' : 'primary'"
            @click="toggleDone(item)"
          >
            {{ item.done ? '取消完成' : '标记完成' }}
          </van-button>
          <van-button
            size="small"
            plain
            @click="showToast('演示：增量重排将在 glean-plan 接入后启用')"
          >
            一键重排
          </van-button>
        </div>
      </article>
    </div>
  </div>
</template>

<style scoped>
.day-switch {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-bottom: 12px;
}

.day-btn {
  padding: 9px 6px;
  border-radius: 8px;
  border: 1px solid var(--line);
  background: var(--paper);
  color: var(--ink-soft);
  font-size: 13px;
  cursor: pointer;
}

.day-btn.is-active {
  border-color: var(--pine);
  background: var(--pine-wash);
  color: var(--pine);
  font-weight: 600;
}

.schedule-card.is-done {
  opacity: 0.65;
}

.schedule-time {
  font-family: var(--font-display);
  font-size: 17px;
  color: var(--pine);
}

.schedule-tags {
  display: flex;
  gap: 6px;
}

.schedule-title {
  margin-top: 8px;
  font-size: 15px;
  font-weight: 600;
  color: var(--ink);
}

.schedule-card.is-done .schedule-title {
  text-decoration: line-through;
}

.schedule-place {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-top: 6px;
  font-size: 12px;
  color: var(--ink-soft);
}

.schedule-reason {
  margin-top: 8px;
  padding: 8px 10px;
  border-radius: 6px;
  background: var(--surface);
  font-size: 12px;
  color: var(--muted);
}

.schedule-foot {
  display: flex;
  justify-content: flex-end;
  gap: 8px;
  margin-top: 10px;
}
</style>
