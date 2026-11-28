import type { CapacitorConfig } from '@capacitor/cli'

const config: CapacitorConfig = {
  appId: 'com.soothingtech.glean',
  appName: '拾零',
  webDir: 'dist',
  server: {
    // 设为 http 避免 WebView 从 https://localhost 请求局域网 HTTP 后端触发 Mixed Content 拦截
    androidScheme: 'http',
    cleartext: true,
  },
  android: {
    allowMixedContent: true,
  },
}

export default config
