<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { sendSmsCode } from '@/api/account'
import { ApiError, notifyError } from '@/api/http'
import { useAuthStore } from '@/stores/auth'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const phone = ref('')
const code = ref('')
const submitting = ref(false)
const sending = ref(false)
const countdown = ref(0)
const errorText = ref('')
const phoneTouched = ref(false)
const sendAttempted = ref(false)
/** 记录已成功发送验证码的手机号，切换手机号或未发送验证码时禁止直接点击「进入」 */
const sentPhone = ref<string | null>(null)

const validPhone = computed(() => /^1[3-9]\d{9}$/.test(phone.value))
const phoneError = computed(() => {
  const val = phone.value
  if (!val) {
    return phoneTouched.value || sendAttempted.value ? '请输入手机号' : ''
  }
  if (/[^\d]/.test(val)) {
    return '手机号只能包含数字，请勿输入字母、空格或符号'
  }
  if (!val.startsWith('1')) {
    return '手机号须以 1 开头'
  }
  if (val.length >= 2 && !/^1[3-9]/.test(val)) {
    return '手机号第二位须为 3–9'
  }
  if (val.length > 11) {
    return `手机号应为 11 位数字（当前已输入 ${val.length} 位）`
  }
  if (val.length < 11 && (phoneTouched.value || sendAttempted.value)) {
    return `请输入完整的 11 位手机号（当前已输入 ${val.length} 位）`
  }
  return ''
})
const codeSentForCurrentPhone = computed(
  () => validPhone.value && sentPhone.value === phone.value,
)
const canSubmit = computed(
  () => codeSentForCurrentPhone.value && /^\d{4,8}$/.test(code.value.trim()),
)

const pieces = [
  { offset: '-26px', delay: '0ms', solid: false },
  { offset: '14px', delay: '60ms', solid: false },
  { offset: '-12px', delay: '120ms', solid: false },
  { offset: '22px', delay: '180ms', solid: true },
  { offset: '-18px', delay: '240ms', solid: false },
  { offset: '8px', delay: '300ms', solid: false },
]

let timer: number | undefined

onMounted(() => {
  if (route.query.expired) {
    errorText.value = '登录状态已失效，请重新登录。'
  }
})

async function send() {
  sendAttempted.value = true
  phoneTouched.value = true
  if (!validPhone.value) {
    return
  }
  sending.value = true
  errorText.value = ''
  try {
    await sendSmsCode(phone.value)
    sentPhone.value = phone.value
    ElMessage.success('验证码已下发（开发环境固定为 123456）')
    countdown.value = 60
    window.clearInterval(timer)
    timer = window.setInterval(() => {
      countdown.value -= 1
      if (countdown.value <= 0) window.clearInterval(timer)
    }, 1000)
  } catch (error) {
    errorText.value = error instanceof ApiError ? error.message : '验证码发送失败'
  } finally {
    sending.value = false
  }
}

async function submit() {
  if (!codeSentForCurrentPhone.value) {
    errorText.value = '请先点击「获取验证码」后再进入。'
    return
  }
  if (!canSubmit.value) return
  submitting.value = true
  errorText.value = ''
  try {
    await auth.login(phone.value, code.value.trim())
    const redirect = route.query.redirect
    await router.replace(typeof redirect === 'string' ? redirect : { name: 'calendar' })
  } catch (error) {
    errorText.value = error instanceof ApiError ? error.message : '登录失败'
    if (!(error instanceof ApiError)) notifyError(error)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="login">
    <aside class="login__aside">
      <div class="aside__top">
        <div class="wordmark">
          <span class="wordmark__cn">拾零</span>
          <span class="wordmark__en">Glean</span>
        </div>

        <div class="fragments" aria-hidden="true">
          <span
            v-for="(piece, index) in pieces"
            :key="index"
            class="fragments__piece"
            :class="{ 'fragments__piece--solid': piece.solid }"
            :style="{ '--offset': piece.offset, '--delay': piece.delay }"
          />
        </div>
      </div>

      <p class="aside__lede">
        把散落在聊天、通知、截图里的待办拾起来，
        按时间与地点排进一张表，到时间提醒你。
      </p>
    </aside>

    <main class="login__main">
      <form class="form" @submit.prevent="submit">
        <h1 class="form__title">登录</h1>

        <label class="field" :class="{ 'field--error': Boolean(phoneError) }">
          <span class="field__label">手机号</span>
          <el-input
            v-model="phone"
            size="large"
            maxlength="20"
            placeholder="11 位手机号"
            autocomplete="tel"
            @blur="phoneTouched = true"
            @input="errorText = ''"
          />
          <span v-if="phoneError" class="field__error" role="alert">{{ phoneError }}</span>
        </label>

        <label class="field">
          <span class="field__label">验证码</span>
          <div class="field__row">
            <el-input
              v-model="code"
              size="large"
              maxlength="8"
              placeholder="6 位验证码"
              autocomplete="one-time-code"
            />
            <el-button
              size="large"
              :loading="sending"
              :disabled="countdown > 0"
              @click="send"
            >
              {{ countdown > 0 ? `${countdown}s` : '获取验证码' }}
            </el-button>
          </div>
        </label>

        <el-button
          class="form__submit"
          type="primary"
          size="large"
          native-type="submit"
          :loading="submitting"
          :disabled="!canSubmit"
        >
          进入
        </el-button>

        <p v-if="errorText" class="form__note form__note--warn" role="alert">{{ errorText }}</p>
      </form>
    </main>
  </div>
</template>
