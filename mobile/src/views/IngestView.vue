<script setup lang="ts">
import { computed, onBeforeUnmount, reactive, ref } from 'vue'
import { useRouter } from 'vue-router'
import { showImagePreview, showToast } from 'vant'
import {
  analyzeScreenshots,
  ingestManualJson,
  ingestManualMultipart,
  previewPrefilter,
  transcribeAudio,
} from '@glean/shared/api/ingest'
import { ApiError, notifyError } from '@glean/shared/api/http'
import type {
  ManualIngestResult,
  PrefilterPreviewResult,
  ScreenshotBatchOcrResponse,
} from '@glean/shared/types/api'

const MAX_IMAGES = 5
const MAX_MEDIA_BYTES = 10 * 1024 * 1024

interface UploadedThumb {
  id: string
  file: File
  thumbUrl: string
}

const router = useRouter()

const channels: Array<{ value: 'TEXT' | 'OCR' | 'VOICE'; label: string }> = [
  { value: 'TEXT', label: '文本输入' },
  { value: 'OCR', label: '截图识别' },
  { value: 'VOICE', label: '语音转写' },
]

const presets = [
  {
    label: '📦 取快递取件码',
    text: '周五下午三点前到菜鸟驿站取下快递，取件码 8-2-1234',
    senderId: '13800001234',
    conversationId: 'SMS-菜鸟驿站',
  },
  {
    label: '⚡ 宿舍缴电费',
    text: '本周五前交宿舍 3 栋电费 50 元，逾期断电',
    senderId: '宿管阿姨',
    conversationId: '宿舍楼通知群',
  },
  {
    label: '📚 图书馆还书',
    text: '借阅到期提醒：请于明天 17:00 前到中心图书馆归还《操作系统概念》',
    senderId: '图书馆系统',
    conversationId: '学校消息中心',
  },
  {
    label: '🏥 校医院预约',
    text: '请于下周一上午 9:00 前到校医院预约入学复查体检',
    senderId: '辅导员',
    conversationId: '年级通知群',
  },
  {
    label: '💬 普通闲聊（规则过滤）',
    text: '哈哈哈哈今天天气真不错，晚上吃啥',
    senderId: '室友',
    conversationId: '302 寝室群',
  },
]

const form = reactive({
  channel: 'TEXT' as 'TEXT' | 'OCR' | 'VOICE',
  text: '',
  senderId: '',
  conversationId: '',
})

// 截图识别状态
const uploadedImages = ref<UploadedThumb[]>([])
const mergedOcr = reactive({
  chatType: 'UNKNOWN' as 'GROUP' | 'PRIVATE' | 'UNKNOWN',
  conversationName: '',
  sender: '',
  dialogueContent: '',
  recognized: false,
})
const galleryInputRef = ref<HTMLInputElement | null>(null)
const cameraInputRef = ref<HTMLInputElement | null>(null)
const audioInputRef = ref<HTMLInputElement | null>(null)
const analyzingImages = ref(false)
const transcribingAudio = ref(false)

const submitting = ref(false)
const previewing = ref(false)
const prefilterResult = ref<PrefilterPreviewResult | null>(null)
const submitResult = ref<ManualIngestResult | null>(null)
const needConsentHint = ref(false)

const mergedMissingFields = computed(() => {
  if (uploadedImages.value.length === 0 || analyzingImages.value) return [] as string[]
  const missing: string[] = []
  if (mergedOcr.dialogueContent.trim().length < 2) missing.push('对话内容')
  if (mergedOcr.chatType === 'UNKNOWN') missing.push('群聊/私聊类型')
  if (!mergedOcr.conversationName.trim()) missing.push('群聊/私聊名称')
  if (!mergedOcr.sender.trim()) missing.push('发言者')
  return missing
})

const isMergedOcrComplete = computed(
  () => uploadedImages.value.length > 0 && !analyzingImages.value && mergedMissingFields.value.length === 0,
)

function generateIdempotencyKey(): string {
  if (typeof crypto !== 'undefined' && typeof crypto.randomUUID === 'function') {
    return crypto.randomUUID()
  }
  return `m-${Date.now()}-${Math.random().toString(36).slice(2, 10)}`
}

function selectChannel(ch: 'TEXT' | 'OCR' | 'VOICE') {
  form.channel = ch
  submitResult.value = null
  needConsentHint.value = false
  void runPreview()
}

async function applyPreset(preset: (typeof presets)[number]) {
  form.text = preset.text
  form.senderId = preset.senderId
  form.conversationId = preset.conversationId
  submitResult.value = null
  needConsentHint.value = false
  await runPreview()
}

async function runPreview() {
  const target =
    form.channel === 'OCR' ? mergedOcr.dialogueContent.trim() : form.text.trim()
  if (!target) {
    prefilterResult.value = null
    return
  }
  previewing.value = true
  try {
    prefilterResult.value = await previewPrefilter(target)
  } catch {
    // 预览失败不阻断投递
  } finally {
    previewing.value = false
  }
}

function resetMergedOcr() {
  mergedOcr.chatType = 'UNKNOWN'
  mergedOcr.conversationName = ''
  mergedOcr.sender = ''
  mergedOcr.dialogueContent = ''
  mergedOcr.recognized = false
}

async function analyzeCurrentImages(showHint = true) {
  if (uploadedImages.value.length === 0) {
    resetMergedOcr()
    await runPreview()
    return
  }
  analyzingImages.value = true
  try {
    const fd = new FormData()
    for (const item of uploadedImages.value) {
      fd.append('files', item.file)
    }
    const resp: ScreenshotBatchOcrResponse = await analyzeScreenshots(fd)
    const m = resp.merged
    mergedOcr.recognized = m.recognized
    mergedOcr.chatType = m.chatType
    mergedOcr.conversationName = m.conversationName ?? ''
    mergedOcr.sender = m.sender ?? ''
    mergedOcr.dialogueContent = m.dialogueContent ?? ''

    if (showHint) {
      if (mergedMissingFields.value.length === 0) {
        showToast(`已识别 ${uploadedImages.value.length} 张截图，可直接投递`)
      } else {
        showToast(`已识别，待补充：${mergedMissingFields.value.join('、')}`)
      }
    }
    await runPreview()
  } catch (error) {
    resetMergedOcr()
    notifyError(error)
  } finally {
    analyzingImages.value = false
  }
}

async function addImages(incoming: File[]) {
  if (incoming.length === 0) return
  const valid: File[] = []
  for (const f of incoming) {
    if (!f.type.startsWith('image/') && !/\.(png|jpe?g|webp|bmp|gif)$/i.test(f.name)) {
      showToast(`「${f.name}」不是支持的图片格式`)
      continue
    }
    if (f.size === 0) {
      showToast(`「${f.name}」文件为空`)
      continue
    }
    if (f.size > MAX_MEDIA_BYTES) {
      showToast(`「${f.name}」超过 10 MB 限制`)
      continue
    }
    valid.push(f)
  }
  if (valid.length === 0) return

  const remaining = MAX_IMAGES - uploadedImages.value.length
  if (remaining <= 0) {
    showToast(`最多选择 ${MAX_IMAGES} 张截图`)
    return
  }
  if (valid.length > remaining) {
    showToast(`最多 ${MAX_IMAGES} 张，已截取前 ${remaining} 张`)
  }
  for (const file of valid.slice(0, remaining)) {
    uploadedImages.value.push({
      id: generateIdempotencyKey(),
      file,
      thumbUrl: URL.createObjectURL(file),
    })
  }
  await analyzeCurrentImages(true)
}

function onImageFileChange(event: Event) {
  const input = event.target as HTMLInputElement
  const files = input.files ? Array.from(input.files) : []
  input.value = ''
  if (files.length > 0) {
    void addImages(files)
  }
}

function removeUploadedImage(id: string) {
  const idx = uploadedImages.value.findIndex((i) => i.id === id)
  if (idx >= 0) {
    URL.revokeObjectURL(uploadedImages.value[idx].thumbUrl)
    uploadedImages.value.splice(idx, 1)
  }
  void analyzeCurrentImages(false)
}

function previewSelectedImage(idx: number) {
  showImagePreview({
    images: uploadedImages.value.map((i) => i.thumbUrl),
    startPosition: idx,
    closeable: true,
  })
}

async function onAudioFileChange(event: Event) {
  const input = event.target as HTMLInputElement
  const file = input.files?.[0]
  input.value = ''
  if (!file) return

  if (file.size === 0) {
    showToast('录音文件为空')
    return
  }
  if (file.size > MAX_MEDIA_BYTES) {
    showToast(`录音超过 10 MB 限制`)
    return
  }
  if (!file.type.startsWith('audio/') && !/\.(mp3|wav|m4a|aac|ogg|flac)$/i.test(file.name)) {
    showToast('请选择 MP3 / WAV / M4A 音频文件')
    return
  }

  transcribingAudio.value = true
  try {
    const fd = new FormData()
    fd.append('file', file)
    const res = await transcribeAudio(fd)
    if (!res.text?.trim()) {
      showToast('未识别到有效语音内容')
      return
    }
    form.text = res.text.trim()
    await runPreview()
    showToast('语音识别完成，请核对后投递')
  } catch (error) {
    notifyError(error)
  } finally {
    transcribingAudio.value = false
  }
}

async function handleSubmit() {
  if (form.channel === 'OCR') {
    if (analyzingImages.value) {
      showToast('截图正在识别中，请稍候')
      return
    }
    if (uploadedImages.value.length === 0) {
      showToast('请先从相册选图或拍照上传截图')
      return
    }
    if (mergedMissingFields.value.length > 0) {
      showToast(`请补充：${mergedMissingFields.value.join('、')}`)
      return
    }

    submitting.value = true
    needConsentHint.value = false
    try {
      const idempotencyKey = generateIdempotencyKey()
      const fd = new FormData()
      fd.append('channel', 'OCR')
      fd.append('text', mergedOcr.dialogueContent.trim())
      fd.append('chatType', mergedOcr.chatType)
      fd.append('conversationId', mergedOcr.conversationName.trim())
      fd.append('senderId', mergedOcr.sender.trim())
      fd.append(
        'ocrOverrides',
        JSON.stringify([
          {
            chatType: mergedOcr.chatType,
            conversationName: mergedOcr.conversationName.trim(),
            sender: mergedOcr.sender.trim(),
            dialogueContent: mergedOcr.dialogueContent.trim(),
          },
        ]),
      )
      for (const item of uploadedImages.value) {
        fd.append('files', item.file)
      }
      const res = await ingestManualMultipart(fd, idempotencyKey)
      submitResult.value = res
      showToast(res.deduped ? '5 分钟内重复内容已去重' : res.accepted ? '截图识别并存图成功' : '已接收（未命中待办特征）')
    } catch (error) {
      if (error instanceof ApiError && error.code === 'E5005') {
        needConsentHint.value = true
      }
      notifyError(error)
    } finally {
      submitting.value = false
    }
    return
  }

  const text = form.text.trim()
  if (!text) {
    showToast('请先输入或上传录音转写内容')
    return
  }
  submitting.value = true
  needConsentHint.value = false
  try {
    const idempotencyKey = generateIdempotencyKey()
    const res = await ingestManualJson(
      {
        text,
        channel: form.channel,
        senderId: form.senderId.trim() || undefined,
        conversationId: form.conversationId.trim() || undefined,
        capturedAt: new Date().toISOString(),
        clientRequestId: idempotencyKey,
      },
      idempotencyKey,
    )
    submitResult.value = res
    if (res.deduped) {
      showToast('5 分钟内重复内容已静默去重')
    } else if (res.accepted) {
      showToast('投递成功，已命中待办特征并入库')
    } else {
      showToast('已接收，未命中待办关键词（规则过滤）')
    }
  } catch (error) {
    if (error instanceof ApiError && error.code === 'E5005') {
      needConsentHint.value = true
    }
    notifyError(error)
  } finally {
    submitting.value = false
  }
}

onBeforeUnmount(() => {
  for (const item of uploadedImages.value) {
    URL.revokeObjectURL(item.thumbUrl)
  }
})
</script>

<template>
  <div class="glean-page">
    <section class="glean-card">
      <div class="glean-card__head">
        <div>
          <h2 class="glean-card__title">手动投递</h2>
          <p class="glean-card__sub">
            L1 级别即可使用文本、截图 OCR（默认留存原图）与本地 MP3 语音转写。
          </p>
        </div>
        <span class="glean-chip glean-chip--pine">需 L1+</span>
      </div>

      <div class="channel-row">
        <button
          v-for="ch in channels"
          :key="ch.value"
          type="button"
          class="channel-btn"
          :class="{ 'is-active': form.channel === ch.value }"
          @click="selectChannel(ch.value)"
        >
          {{ ch.label }}
        </button>
      </div>

      <!-- 模式 1：文本输入 -->
      <template v-if="form.channel === 'TEXT'">
        <div class="preset-section">
          <span class="preset-label">校园高频测试文案（点击一键填入）：</span>
          <div class="glean-preset-list">
            <button
              v-for="p in presets"
              :key="p.label"
              type="button"
              class="glean-preset-btn"
              @click="applyPreset(p)"
            >
              {{ p.label }}
            </button>
          </div>
        </div>

        <van-cell-group inset class="ingest-fields">
          <van-field
            v-model="form.text"
            rows="4"
            autosize
            type="textarea"
            maxlength="500"
            show-word-limit
            placeholder="粘贴微信/QQ 通知、快递短信或输入待办事项……"
            @blur="runPreview"
          />
          <van-field
            v-model="form.senderId"
            label="发送者"
            placeholder="可选，服务端自动对手机号脱敏"
            clearable
          />
          <van-field
            v-model="form.conversationId"
            label="来源会话"
            placeholder="可选，如 宿舍群 / SMS"
            clearable
          />
        </van-cell-group>
      </template>

      <!-- 模式 2：截图识别（支持相册多选 ≤5 张 & 拍照上传） -->
      <template v-else-if="form.channel === 'OCR'">
        <input
          ref="galleryInputRef"
          type="file"
          accept="image/*"
          multiple
          style="display: none"
          @change="onImageFileChange"
        />
        <input
          ref="cameraInputRef"
          type="file"
          accept="image/*"
          capture="environment"
          style="display: none"
          @change="onImageFileChange"
        />

        <div class="ocr-upload-btns">
          <van-button
            size="small"
            plain
            type="primary"
            icon="photo-o"
            :disabled="uploadedImages.length >= MAX_IMAGES"
            @click="galleryInputRef?.click()"
          >
            相册选图（{{ uploadedImages.length }}/{{ MAX_IMAGES }}）
          </van-button>
          <van-button
            size="small"
            type="primary"
            icon="photograph"
            :disabled="uploadedImages.length >= MAX_IMAGES"
            @click="cameraInputRef?.click()"
          >
            拍照上传
          </van-button>
        </div>
        <p class="ocr-tip">单次最多 5 张（每张 ≤ 10 MB），自动识别文字并默认加密留存原图。</p>

        <div v-if="uploadedImages.length > 0" class="m-ocr-thumbs">
          <div v-for="(item, idx) in uploadedImages" :key="item.id" class="m-ocr-thumb">
            <img :src="item.thumbUrl" :alt="item.file.name" @click="previewSelectedImage(idx)" />
            <button type="button" class="m-ocr-thumb__del" @click="removeUploadedImage(item.id)">×</button>
          </div>
        </div>

        <div v-if="uploadedImages.length > 0" class="m-ocr-box">
          <div class="m-ocr-box__head">
            <span>合并识别结果</span>
            <span v-if="analyzingImages" class="glean-chip glean-chip--muted">识别中…</span>
            <span v-else-if="isMergedOcrComplete" class="glean-chip glean-chip--pine">识别完整</span>
            <span v-else class="glean-chip glean-chip--warn">待补充字段</span>
          </div>

          <div class="m-ocr-type-row">
            <button
              v-for="opt in [
                { v: 'GROUP', l: '群聊' },
                { v: 'PRIVATE', l: '私聊' },
                { v: 'UNKNOWN', l: '未识别' },
              ]"
              :key="opt.v"
              type="button"
              class="m-type-pill"
              :class="{ 'is-active': mergedOcr.chatType === opt.v }"
              @click="mergedOcr.chatType = opt.v as 'GROUP' | 'PRIVATE' | 'UNKNOWN'"
            >
              {{ opt.l }}
            </button>
          </div>

          <van-cell-group inset class="ingest-fields">
            <van-field
              v-model="mergedOcr.conversationName"
              label="会话名称"
              placeholder="群聊名称或私聊对象"
              clearable
            />
            <van-field
              v-model="mergedOcr.sender"
              label="发言者"
              placeholder="消息发送者"
              clearable
            />
            <van-field
              v-model="mergedOcr.dialogueContent"
              rows="4"
              autosize
              type="textarea"
              maxlength="500"
              show-word-limit
              placeholder="识别出的聊天正文（可核对微调）"
              @blur="runPreview"
            />
          </van-cell-group>

          <p v-if="!analyzingImages && mergedMissingFields.length > 0" class="m-ocr-missing">
            当前缺少：{{ mergedMissingFields.join('、') }}
          </p>
        </div>
      </template>

      <!-- 模式 3：语音转写（支持上传 MP3 录音） -->
      <template v-else>
        <input
          ref="audioInputRef"
          type="file"
          accept="audio/*,.mp3"
          style="display: none"
          @change="onAudioFileChange"
        />

        <div class="voice-upload-row">
          <van-button
            size="small"
            type="primary"
            plain
            block
            icon="music-o"
            :loading="transcribingAudio"
            loading-text="正在识别录音…"
            @click="audioInputRef?.click()"
          >
            上传 MP3 / 录音文件（≤ 10 MB）
          </van-button>
          <p class="ocr-tip">使用本地 SenseVoice 模型离线转写，完成后自动回填下方文本框。</p>
        </div>

        <van-cell-group inset class="ingest-fields">
          <van-field
            v-model="form.text"
            rows="4"
            autosize
            type="textarea"
            maxlength="500"
            show-word-limit
            placeholder="上传 MP3 录音后将自动回填转写文本，也可手动编辑……"
            @blur="runPreview"
          />
          <van-field
            v-model="form.senderId"
            label="说话人"
            placeholder="可选"
            clearable
          />
          <van-field
            v-model="form.conversationId"
            label="记录场景"
            placeholder="可选，如 语音速记"
            clearable
          />
        </van-cell-group>
      </template>

      <div v-if="prefilterResult" class="preview-box">
        <span class="glean-chip" :class="prefilterResult.hit ? 'glean-chip--pine' : 'glean-chip--muted'">
          {{ prefilterResult.hit ? '规则初筛命中' : '未命中待办特征' }}
        </span>
        <span v-if="prefilterResult.suggestedType" class="preview-type">
          建议分类：{{ prefilterResult.suggestedType }}
        </span>
        <span v-if="prefilterResult.matchedKeywords.length" class="preview-kws">
          关键词：{{ prefilterResult.matchedKeywords.join('、') }}
        </span>
      </div>

      <div class="ingest-actions">
        <van-button plain type="primary" :loading="previewing" @click="runPreview">
          初筛预览
        </van-button>
        <van-button type="primary" :loading="submitting || analyzingImages || transcribingAudio" @click="handleSubmit">
          立即投递
        </van-button>
      </div>
    </section>

    <section v-if="needConsentHint" class="glean-card consent-warn">
      <div class="glean-card__title">当前授权级别不足（E5005）</div>
      <p class="glean-card__sub">您当前处于 L0 关闭状态，请先前往「我的」开启至少 L1 手动投递授权。</p>
      <van-button
        size="small"
        type="primary"
        style="margin-top: 10px"
        @click="router.push('/me')"
      >
        前往调整授权
      </van-button>
    </section>

    <section v-if="submitResult" class="glean-card result-card">
      <div class="glean-card__head">
        <h3 class="glean-card__title">投递回执</h3>
        <span
          class="glean-chip"
          :class="submitResult.accepted ? 'glean-chip--pine' : 'glean-chip--warn'"
        >
          {{
            submitResult.deduped
              ? '指纹去重（E1003）'
              : submitResult.accepted
                ? '已入库并发布抽取事件'
                : '未命中待办特征（D1 过滤）'
          }}
        </span>
      </div>

      <div class="result-meta">
        <div v-if="submitResult.messageId">
          片段 ID：<span class="glean-mono">{{ submitResult.messageId }}</span>
        </div>
        <div v-if="submitResult.matchedKeywords?.length">
          命中关键词：{{ submitResult.matchedKeywords.join('、') }}
        </div>
        <div v-if="submitResult.reason">
          流水状态：<span class="glean-mono">{{ submitResult.reason }}</span>
        </div>
      </div>

      <van-button
        plain
        type="primary"
        size="small"
        block
        style="margin-top: 12px"
        @click="router.push('/inbox')"
      >
        在「收件箱 → 已采集片段」查看
      </van-button>
    </section>
  </div>
</template>

<style scoped>
.channel-row {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  margin-top: 12px;
}

.channel-btn {
  padding: 8px 4px;
  border-radius: 8px;
  border: 1px solid var(--line);
  background: var(--surface);
  color: var(--ink-soft);
  font-size: 12px;
  cursor: pointer;
}

.channel-btn.is-active {
  border-color: var(--pine);
  background: var(--pine-wash);
  color: var(--pine);
  font-weight: 600;
}

.preset-section {
  margin-top: 14px;
}

.preset-label {
  display: block;
  font-size: 12px;
  color: var(--muted);
}

.ingest-fields {
  margin: 12px 0 0 !important;
  border: 1px solid var(--line);
}

.ocr-upload-btns {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 8px;
  margin-top: 12px;
}

.ocr-tip {
  margin-top: 8px;
  font-size: 11px;
  color: var(--muted);
}

.voice-upload-row {
  margin-top: 12px;
}

.m-ocr-thumbs {
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 10px;
}

.m-ocr-thumb {
  position: relative;
  width: 68px;
  height: 76px;
  border-radius: 8px;
  overflow: hidden;
  border: 1px solid var(--line);
}

.m-ocr-thumb img {
  width: 100%;
  height: 100%;
  object-fit: cover;
}

.m-ocr-thumb__del {
  position: absolute;
  top: 2px;
  right: 2px;
  width: 18px;
  height: 18px;
  border: 0;
  border-radius: 999px;
  background: rgba(0, 0, 0, 0.55);
  color: #ffffff;
  font-size: 12px;
  line-height: 18px;
  padding: 0;
}

.m-ocr-box {
  margin-top: 12px;
  padding: 10px;
  border-radius: 10px;
  background: var(--surface);
  border: 1px solid var(--line);
}

.m-ocr-box__head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 13px;
  font-weight: 600;
  color: var(--ink);
}

.m-ocr-type-row {
  display: flex;
  gap: 8px;
  margin-top: 10px;
}

.m-type-pill {
  padding: 4px 10px;
  border-radius: 999px;
  border: 1px solid var(--line);
  background: var(--paper);
  font-size: 11px;
  color: var(--ink-soft);
}

.m-type-pill.is-active {
  border-color: var(--pine);
  background: var(--pine-wash);
  color: var(--pine);
  font-weight: 600;
}

.m-ocr-missing {
  margin-top: 8px;
  font-size: 12px;
  color: var(--warn);
}

.preview-box {
  margin-top: 10px;
  padding: 9px 10px;
  border-radius: 8px;
  background: var(--surface);
  display: flex;
  flex-wrap: wrap;
  align-items: center;
  gap: 8px;
  font-size: 12px;
  color: var(--ink-soft);
}

.ingest-actions {
  display: grid;
  grid-template-columns: 1fr 2fr;
  gap: 10px;
  margin-top: 14px;
}

.consent-warn {
  border-color: var(--warn-line);
  background: var(--warn-wash);
}

.result-card {
  border-left: 3px solid var(--pine);
}

.result-meta {
  margin-top: 10px;
  font-size: 12px;
  color: var(--ink-soft);
  line-height: 1.7;
  word-break: break-all;
}
</style>
