<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { showToast } from 'vant'
import { fetchConsent, sendSmsCode } from '@glean/shared/api/account'
import { ApiError, notifyError } from '@glean/shared/api/http'
import { useAuthStore } from '@glean/shared/stores/auth'
import ServerConfigDialog from '@/components/ServerConfigDialog.vue'
import { serverOriginState } from '@/config/server'
import { isNativeAndroid, syncNativeFromState } from '@/native/gleanNative'

const auth = useAuthStore()
const router = useRouter()
const route = useRoute()

const phone = ref('13800000000')
const code = ref('')
const sending = ref(false)
const submitting = ref(false)
const countdown = ref(0)
const sentPhone = ref<string | null>(null)
const errorText = ref('')
const showServerDialog = ref(false)

const nativeMode = isNativeAndroid()
const validPhone = computed(() => /^1[3-9]\d{9}$/.test(phone.value.trim()))
const canSubmit = computed(
  () => validPhone.value && /^\d{4,8}$/.test(code.value.trim()),
)

const serverBadgeText = computed(() => {
  if (serverOriginState.value) return serverOriginState.value
  return nativeMode ? '未配置服务器地址（点击设置）' : '本地代理 (/api/v1)'
})

let timer: number | undefined

onMounted(() => {
  if (route.query.expired) {
    errorText.value = '登录状态已失效，请重新登录。'
  }
})

async function handleSendCode() {
  errorText.value = ''
  const targetPhone = phone.value.trim()
  if (!/^1[3-9]\d{9}$/.test(targetPhone)) {
    errorText.value = '请输入正确的 11 位手机号'
    return
  }
  if (nativeMode && !serverOriginState.value) {
    showToast('请先设置电脑后端局域网地址')
    showServerDialog.value = true
    return
  }

  sending.value = true
  try {
    await sendSmsCode(targetPhone)
    sentPhone.value = targetPhone
    showToast('验证码已下发（开发环境固定为 123456）')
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

async function handleLogin() {
  errorText.value = ''
  if (nativeMode && !serverOriginState.value) {
    showToast('请先设置电脑后端局域网地址')
    showServerDialog.value = true
    return
  }
  if (!canSubmit.value) {
    errorText.value = '请输入 11 位手机号与 6 位验证码'
    return
  }

  submitting.value = true
  try {
    await auth.login(phone.value.trim(), code.value.trim(), 'ANDROID')
    try {
      const consent = await fetchConsent()
      await syncNativeFromState({
        level: consent.level,
        notifyApps: Array.isArray(consent.scope?.notifyApps) ? consent.scope.notifyApps : [],
      })
    } catch {
      await syncNativeFromState({ level: auth.level })
    }
    const redirect = route.query.redirect
    await router.replace(typeof redirect === 'string' ? redirect : '/inbox')
  } catch (error) {
    errorText.value = error instanceof ApiError ? error.message : '登录失败'
    if (!(error instanceof ApiError)) notifyError(error)
  } finally {
    submitting.value = false
  }
}
</script>

<template>
  <div class="login-page">
    <header class="login-hero">
      <div class="login-hero__bar">
        <span class="login-hero__tag">Android 端侧采集</span>
        <button type="button" class="server-btn" @click="showServerDialog = true">
          <van-icon name="setting-o" />
          <span>服务器设置</span>
        </button>
      </div>

      <div class="login-hero__brand">
        <span class="login-hero__cn">拾零</span>
        <span class="login-hero__en">GLEAN</span>
      </div>
      <p class="login-hero__sub">
        把散落在聊天、通知、截图里的待办拾起来，按时间与地点排进一张表。
      </p>
    </header>

    <main class="login-main">
      <div class="server-pill" @click="showServerDialog = true">
        <span class="server-pill__dot" :class="{ 'is-ready': Boolean(serverOriginState) || !nativeMode }" />
        <span class="server-pill__label">当前后端：</span>
        <span class="glean-mono server-pill__val">{{ serverBadgeText }}</span>
        <van-icon name="arrow" />
      </div>

      <div class="glean-card login-card">
        <h1 class="login-card__title">手机号登录</h1>
        <p class="login-card__hint">
          将以 <span class="glean-mono">platform: ANDROID</span> 登记设备，可在 PC 总控台统一管理。
        </p>

        <van-cell-group inset class="login-fields">
          <van-field
            v-model="phone"
            label="手机号"
            type="tel"
            maxlength="11"
            placeholder="请输入 11 位手机号"
            clearable
            @update:model-value="errorText = ''"
          />
          <van-field
            v-model="code"
            label="验证码"
            type="digit"
            maxlength="8"
            placeholder="开发环境固定 123456"
            clearable
            @update:model-value="errorText = ''"
          >
            <template #button>
              <van-button
                size="small"
                plain
                type="primary"
                :loading="sending"
                :disabled="countdown > 0"
                @click="handleSendCode"
              >
                {{ countdown > 0 ? `${countdown}s` : '获取验证码' }}
              </van-button>
            </template>
          </van-field>
        </van-cell-group>

        <div v-if="sentPhone === phone.trim()" class="login-dev-tip">
          <span>已发送验证码至 {{ sentPhone }}，演示可直接填入：</span>
          <button type="button" class="quick-fill" @click="code = '123456'">123456</button>
        </div>

        <p v-if="errorText" class="login-err" role="alert">{{ errorText }}</p>

        <van-button
          type="primary"
          block
          round
          size="large"
          class="login-submit"
          :loading="submitting"
          :disabled="!canSubmit"
          @click="handleLogin"
        >
          进入拾零
        </van-button>
      </div>
    </main>

    <ServerConfigDialog v-model:show="showServerDialog" />
  </div>
</template>

<style scoped>
.login-page {
  min-height: 100vh;
  background: var(--surface);
  display: flex;
  flex-direction: column;
}

.login-hero {
  background: var(--pine);
  color: #eaf2ef;
  padding: calc(18px + env(safe-area-inset-top)) 18px 28px;
}

.login-hero__bar {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
}

.login-hero__tag {
  font-size: 11px;
  padding: 3px 9px;
  border-radius: 999px;
  background: rgba(255, 255, 255, 0.14);
  letter-spacing: 0.04em;
}

.server-btn {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  padding: 6px 12px;
  border-radius: 999px;
  border: 1px solid rgba(255, 255, 255, 0.35);
  background: rgba(255, 255, 255, 0.1);
  color: #ffffff;
  font-size: 12px;
  cursor: pointer;
}

.login-hero__brand {
  display: flex;
  align-items: baseline;
  gap: 10px;
  margin-top: 24px;
}

.login-hero__cn {
  font-family: var(--font-display);
  font-size: 36px;
  letter-spacing: 0.12em;
}

.login-hero__en {
  font-size: 13px;
  letter-spacing: 0.32em;
  color: rgba(234, 242, 239, 0.72);
}

.login-hero__sub {
  margin-top: 10px;
  font-size: 13px;
  line-height: 1.65;
  color: rgba(234, 242, 239, 0.88);
}

.login-main {
  padding: 16px 14px 28px;
}

.server-pill {
  display: flex;
  align-items: center;
  gap: 6px;
  padding: 10px 12px;
  margin-bottom: 12px;
  border-radius: 10px;
  background: var(--paper);
  border: 1px solid var(--line);
  font-size: 12px;
  color: var(--ink-soft);
  cursor: pointer;
}

.server-pill__dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--warn);
  flex-shrink: 0;
}

.server-pill__dot.is-ready {
  background: var(--pine);
}

.server-pill__label {
  color: var(--muted);
  flex-shrink: 0;
}

.server-pill__val {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.login-card {
  padding: 18px 14px;
}

.login-card__title {
  font-family: var(--font-display);
  font-size: 22px;
  font-weight: 400;
  color: var(--ink);
}

.login-card__hint {
  margin-top: 4px;
  font-size: 12px;
  color: var(--muted);
}

.login-fields {
  margin: 14px 0 0 !important;
  border: 1px solid var(--line);
}

.login-dev-tip {
  margin-top: 10px;
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 8px 10px;
  border-radius: 8px;
  background: var(--pine-wash);
  color: var(--pine);
  font-size: 12px;
}

.quick-fill {
  border: 1px solid var(--pine);
  background: #ffffff;
  color: var(--pine);
  border-radius: 999px;
  padding: 2px 10px;
  font-size: 12px;
  font-weight: 600;
  cursor: pointer;
}

.login-err {
  margin-top: 10px;
  font-size: 12px;
  color: var(--danger);
}

.login-submit {
  margin-top: 18px;
}
</style>
