import { createApp } from 'vue'
import { createPinia } from 'pinia'
import Vant, { showToast } from 'vant'
import 'vant/lib/index.css'
import { configureHttp } from '@glean/shared/api/http'
import { configureAuth } from '@glean/shared/stores/auth'

import App from './App.vue'
import router from './router'
import { getServerOrigin } from './config/server'
import './styles/mobile.css'

configureHttp({
  getServerOrigin,
  devicePrefix: 'android',
  onNotifyError: (message) => {
    showToast({ message, position: 'bottom' })
  },
})

configureAuth({
  platform: 'ANDROID',
  devicePrefix: 'android',
})

createApp(App).use(createPinia()).use(router).use(Vant).mount('#app')
