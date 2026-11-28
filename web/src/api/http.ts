import { ElMessage } from 'element-plus'
import { configureHttp } from '@glean/shared/api/http'

configureHttp({
  devicePrefix: 'web',
  onNotifyError: (message) => {
    ElMessage.error(message)
  },
})

export * from '@glean/shared/api/http'
