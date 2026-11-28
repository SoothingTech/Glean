<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { showImagePreview } from 'vant'
import { fetchAttachmentBlob } from '@glean/shared/api/ingest'
import { getFragmentAttachmentCount } from '@glean/shared/utils/attachments'
import type { MessageFragment } from '@glean/shared/types/api'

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
const count = computed(() => getFragmentAttachmentCount(props.fragment))

function revokeAll() {
  for (const item of items.value) {
    if (item.url) {
      URL.revokeObjectURL(item.url)
    }
  }
}

async function fetchOne(idx: number) {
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
  revokeAll()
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
  await Promise.all(items.value.map((_, idx) => fetchOne(idx)))
}

function openPreview(idx: number) {
  const validEntries = items.value.filter((item) => Boolean(item.url))
  if (validEntries.length === 0) return
  const startPos = Math.max(
    0,
    validEntries.findIndex((item) => item.index === idx),
  )
  showImagePreview({
    images: validEntries.map((item) => item.url as string),
    startPosition: startPos,
    closeable: true,
  })
}

watch(
  () => [props.fragment.id, props.fragment.attachmentKey, count.value],
  () => {
    void loadAll()
  },
  { immediate: true },
)

onBeforeUnmount(() => {
  revokeAll()
})
</script>

<template>
  <div v-if="items.length > 0" class="m-gallery">
    <div v-for="item in items" :key="`${fragment.id}-${item.index}`" class="m-gallery__item">
      <div v-if="item.loading" class="m-gallery__placeholder">加载中…</div>
      <button
        v-else-if="item.error || !item.url"
        type="button"
        class="m-gallery__placeholder m-gallery__placeholder--err"
        @click="fetchOne(item.index)"
      >
        加载失败·重试
      </button>
      <img
        v-else
        :src="item.url"
        :alt="`截图 ${item.index + 1}`"
        class="m-gallery__img"
        @click="openPreview(item.index)"
      />
    </div>
  </div>
</template>

<style scoped>
.m-gallery {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}

.m-gallery__item {
  display: inline-flex;
}

.m-gallery__img {
  display: block;
  max-height: 92px;
  max-width: 132px;
  width: auto;
  height: auto;
  object-fit: cover;
  border-radius: 8px;
  border: 1px solid var(--line);
  background: var(--surface);
}

.m-gallery__placeholder {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 82px;
  height: 68px;
  padding: 0 8px;
  border-radius: 8px;
  border: 1px dashed var(--line-strong);
  background: var(--surface);
  font-size: 11px;
  color: var(--muted);
}

.m-gallery__placeholder--err {
  color: var(--warn);
  border-color: var(--warn-line);
  background: var(--warn-wash);
  cursor: pointer;
}
</style>
