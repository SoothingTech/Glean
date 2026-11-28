<script setup lang="ts">
import { ref, watch } from 'vue'
import { showToast } from 'vant'
import {
  getServerOrigin,
  normalizeServerOrigin,
  saveServerOrigin,
  testServerHealth,
  type HealthProbeResult,
} from '@/config/server'
import { isNativeAndroid, syncNativeFromState } from '@/native/gleanNative'

const props = defineProps<{
  show: boolean
}>()

const emit = defineEmits<{
  'update:show': [value: boolean]
  saved: [origin: string]
}>()

const inputUrl = ref('')
const testing = ref(false)
const probeResult = ref<HealthProbeResult | null>(null)
const formatError = ref('')

const nativeMode = isNativeAndroid()

watch(
  () => props.show,
  (visible) => {
    if (visible) {
      inputUrl.value = getServerOrigin()
      probeResult.value = null
      formatError.value = ''
    }
  },
)

function applyPreset(url: string) {
  inputUrl.value = url
  formatError.value = ''
  probeResult.value = null
}

async function runHealthCheck() {
  formatError.value = ''
  probeResult.value = null
  try {
    normalizeServerOrigin(inputUrl.value)
  } catch (error) {
    formatError.value = error instanceof Error ? error.message : '地址格式无效'
    return
  }

  testing.value = true
  try {
    probeResult.value = await testServerHealth(inputUrl.value)
  } finally {
    testing.value = false
  }
}

async function handleSave() {
  formatError.value = ''
  try {
    const trimmed = inputUrl.value.trim()
    if (nativeMode && !trimmed) {
      formatError.value = '真机环境请输入后端服务器局域网地址（例如 http://192.168.1.10:8080）'
      return
    }
    const saved = saveServerOrigin(trimmed)
    await syncNativeFromState()
    showToast(saved ? `已切换至 ${saved}` : '已切换为本地代理模式')
    emit('saved', saved)
    emit('update:show', false)
  } catch (error) {
    formatError.value = error instanceof Error ? error.message : '地址格式无效'
  }
}
</script>

<template>
  <van-popup
    :show="show"
    position="bottom"
    round
    safe-area-inset-bottom
    @update:show="emit('update:show', $event)"
  >
    <div class="server-sheet">
      <div class="server-sheet__head">
        <div>
          <h3 class="server-sheet__title">后端服务器地址</h3>
          <p class="server-sheet__sub">
            真机联调时填写电脑局域网 IP 与端口（例如 http://192.168.1.20:8080），保存后立即生效。
          </p>
        </div>
        <van-icon name="cross" size="20" color="#757d84" @click="emit('update:show', false)" />
      </div>

      <van-field
        v-model="inputUrl"
        label="服务器"
        placeholder="http://192.168.x.x:8080"
        clearable
        autocomplete="off"
        class="server-sheet__field"
      />
      <p v-if="formatError" class="server-sheet__err">{{ formatError }}</p>

      <div class="glean-preset-list">
        <button type="button" class="glean-preset-btn" @click="applyPreset('http://127.0.0.1:8080')">
          USB 调试 (127.0.0.1:8080)
        </button>
        <button type="button" class="glean-preset-btn" @click="applyPreset('http://10.0.2.2:8080')">
          Android 模拟器 (10.0.2.2:8080)
        </button>
        <button
          v-if="!nativeMode"
          type="button"
          class="glean-preset-btn"
          @click="applyPreset('')"
        >
          恢复浏览器代理
        </button>
      </div>

      <div
        v-if="probeResult"
        class="server-sheet__probe"
        :class="probeResult.ok ? 'server-sheet__probe--ok' : 'server-sheet__probe--fail'"
      >
        <div class="glean-mono">{{ probeResult.url }}</div>
        <div>{{ probeResult.detail }}</div>
      </div>

      <div class="server-sheet__actions">
        <van-button plain type="primary" block :loading="testing" @click="runHealthCheck">
          测试连通
        </van-button>
        <van-button type="primary" block @click="handleSave">
          保存并生效
        </van-button>
      </div>
    </div>
  </van-popup>
</template>

<style scoped>
.server-sheet {
  padding: 18px 16px 20px;
}

.server-sheet__head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 12px;
  margin-bottom: 12px;
}

.server-sheet__title {
  font-size: 16px;
  font-weight: 600;
  color: var(--ink);
}

.server-sheet__sub {
  margin-top: 4px;
  font-size: 12px;
  color: var(--muted);
}

.server-sheet__field {
  border: 1px solid var(--line);
  border-radius: 8px;
}

.server-sheet__err {
  margin-top: 6px;
  font-size: 12px;
  color: var(--danger);
}

.server-sheet__probe {
  margin-top: 12px;
  padding: 10px 12px;
  border-radius: 8px;
  font-size: 12px;
  line-height: 1.5;
}

.server-sheet__probe--ok {
  background: var(--pine-wash);
  color: var(--pine);
}

.server-sheet__probe--fail {
  background: var(--warn-wash);
  color: var(--danger);
}

.server-sheet__actions {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
  margin-top: 16px;
}
</style>
