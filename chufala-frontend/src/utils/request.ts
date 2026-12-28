import { useTokenStore } from '@/stores/token'
import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'

const instance = axios.create({ baseURL: '/api' })
let renewal: { session: number, pending: Promise<void> } | undefined

instance.interceptors.request.use(config => {
  const store = useTokenStore()
  if (config.session !== undefined && config.session !== store.session) {
    throw new axios.CanceledError('登录账号已改变')
  }
  config.session = store.session
  if (config.skipInterceptors || /\/auth\/(login|sendVerificationCode|register)/.test(config.url ?? '')) return config
  if (!store.accessToken) {
    ElMessage.warning('请先登录账号！')
    router.push('/login')
    throw new axios.CanceledError('未登录')
  }
  config.headers.Authorization = 'Bearer ' + store.accessToken
  return config
})

function expire() {
  useTokenStore().removeToken()
  ElMessage.warning('登录已过期，请重新登录')
  router.push('/login')
}

instance.interceptors.response.use(result => {
  if (result.config.session !== useTokenStore().session) throw new axios.CanceledError('登录账号已改变')
  if (['text', 'blob'].includes(result.config.responseType ?? '')) return result.data
  if (result.data.code == 0) return result.data
  if (!result.config.quiet) ElMessage.error(result.data.message || '未知错误')
  return Promise.reject(result.data)
}, async err => {
  const config = err.config
  const store = useTokenStore()
  if (!config || config.session !== store.session || config.skipInterceptors) throw err
  const status = err.response?.status
  if (status === 401 && config.headers.Authorization) {
    if (!store.refreshToken || config.renewed) {
      expire()
      throw err
    }
    // 同一登录批次共用续期结果。切号、退出或续期失败时，所有等待者一起失效。
    const session = store.session
    if (config.headers.Authorization === 'Bearer ' + store.accessToken) {
      if (renewal?.session !== session) {
        const pending = instance.post('/auth/refreshToken', { refreshToken: store.refreshToken },
          { skipInterceptors: true, session, timeout: 15000 })
          .then(({ data }) => {
            if (session === store.session) store.setToken(data.accessToken, data.refreshToken, true)
          })
          .catch(error => {
            if (session === store.session) expire()
            throw error
          })
          .finally(() => { if (renewal?.session === session) renewal = undefined })
        renewal = { session, pending }
      }
      await renewal.pending
    }
    config.renewed = true
    return instance(config)
  }
  if (!config.quiet) {
    if (status === 403) ElMessage.error('您没有权限执行此操作！')
    if (status === 404) ElMessage.error('请求的资源不存在！')
    if (status === 500) ElMessage.error('服务器异常，请稍后再试！')
  }
  throw err
})

export default instance
