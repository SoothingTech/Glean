<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { fetchAttachmentBlob } from '@/api/ingest'
import { getFragmentAttachmentCount } from '@glean/shared/utils/attachments'
import type { MessageFragment } from '@/types/api'

interface ThumbState {
  index: number
  url: string | null
  loading: boolean
  error: boolean
}

const props = defineProps<{
  fragment: MessageFragment
}>()

const items = ref<ThumbState[]>([])
const previewOpen = ref(false)
const activeIndex = ref(0)

const count = computed(() => getFragmentAttachmentCount(props.fragment))
const activeItem = computed(() => items.value[activeIndex.value] ?? null)

function revokeAllUrls() {
  for (const item of items.value) {
    if (item.url) {
      URL.revokeObjectURL(item.url)
    }
  }
}

async function fetchSingle(idx: number) {
  const target = items.value[idx]
  if (!target) return
  target.loading = true
  target.error = false
  if (target.url) {
    URL.revokeObjectURL(target.url)
    target.url = null
  }
  try {
    const blob = await fetchAttachmentBlob(props.fragment.id, idx)
    if (!items.value[idx]) return
    items.value[idx].url = URL.createObjectURL(blob)
  } catch {
    if (items.value[idx]) {
      items.value[idx].error = true
    }
  } finally {
    if (items.value[idx]) {
      items.value[idx].loading = false
    }
  }
}

async function loadAll() {
  revokeAllUrls()
  const total = count.value
  if (total <= 0) {
    items.value = []
    return
  }
  items.value = Array.from({ length: total }, (_, index) => ({
    index,
    url: null,
    loading: true,
    error: false,
  }))
  await Promise.all(items.value.map((_, idx) => fetchSingle(idx)))
}

function openPreview(idx: number) {
  if (!items.value[idx]?.url) return
  activeIndex.value = idx
  previewOpen.value = true
}

function prevImage() {
  if (items.value.length <= 1) return
  activeIndex.value = (activeIndex.value - 1 + items.value.length) % items.value.length
}

function nextImage() {
  if (items.value.length <= 1) return
  activeIndex.value = (activeIndex.value + 1) % items.value.length
}

watch(
  () => [props.fragment.id, props.fragment.attachmentKey, count.value],
  () => {
    void loadAll()
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  revokeAllUrls()
})
</script>

<template>
  <div v-if="items.length > 0" class="fragment-gallery">
    <div v-for="item in items" :key="`${fragment.id}-${item.index}`" class="fragment-thumb-wrap">
      <div v-if="item.loading" class="fragment-thumb-placeholder">
        <span>加载中…</span>
      </div>

      <button
        v-else-if="item.error || !item.url"
        type="button"
        class="fragment-thumb-placeholder fragment-thumb-placeholder--error"
        title="图片加载失败，点击重试"
        @click="fetchSingle(item.index)"
      >
        <span>加载失败 · 重试</span>
      </button>

      <img
        v-else
        :src="item.url"
        :alt="`采集截图 ${item.index + 1}`"
        class="fragment-thumb"
        title="点击放大预览"
        @click="openPreview(item.index)"
      />
    </div>

    <el-dialog
      v-model="previewOpen"
      :title="`截图预览（${activeIndex + 1} / ${items.length}）`"
      width="680px"
      append-to-body
    >
      <div class="gallery-preview-stage">
        <img
          v-if="activeItem?.url"
          :src="activeItem.url"
          :alt="`截图 ${activeIndex + 1}`"
          class="gallery-preview-img"
        />
        <div v-else class="fragment-thumb-placeholder" style="width: 240px; height: 180px">
          图片不可用
        </div>
      </div>

      <template v-if="items.length > 1" #footer>
        <div class="gallery-preview-nav">
          <el-button @click="prevImage">← 上一张</el-button>
          <span class="field-hint mono">{{ activeIndex + 1 }} / {{ items.length }}</span>
          <el-button @click="nextImage">下一张 →</el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>
