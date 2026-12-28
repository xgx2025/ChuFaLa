import { readSse } from './sse'
import { useTokenStore } from '@/stores/token'

interface SseOptions {
  onMessage: (data: string, event?: string, id?: string) => void
  onError?: (error: Error) => void
  onOpen?: () => void
  onClose?: () => void
  lastEventId?: string
  stopWhen?: (event: string) => boolean
}

export class SseHttpError extends Error {
  constructor(public readonly status: number) {
    super(`SSE 连接失败: ${status}`)
  }
}

/**
 * 支持 Bearer Token 的 SSE 客户端（基于 fetch + ReadableStream）
 */
export function authSse(url: string, options: SseOptions) {
  const tokenStore = useTokenStore()
  const { onMessage, onError, onOpen, onClose, lastEventId } = options

  // 获取 token（和 axios 拦截器逻辑一致）
  if (!tokenStore.accessToken) {
    onError?.(new SseHttpError(401))
    return { close: () => {} }
  }

  const abortController = new AbortController()
  const { signal } = abortController

  // 构造带 Token 的请求
  fetch(url, {
    method: 'GET',
    headers: {
      'Accept': 'text/event-stream',
      'Cache-Control': 'no-cache',
      'Connection': 'keep-alive',
      'Authorization': `Bearer ${tokenStore.accessToken}`,
      ...(lastEventId ? { 'Last-Event-ID': lastEventId } : {}),
    },
    signal,
  })
    .then(async (response) => {
      if (!response.ok || !response.body) {
        throw new SseHttpError(response.status)
      }

      onOpen?.()

      await readSse(response.body, (data, event, id) => {
        if (!signal.aborted) onMessage(data, event, id)
        return signal.aborted || (options.stopWhen?.(event) ?? (event === 'complete' || event === 'failed'))
      }, signal)
      if (!signal.aborted) onClose?.()
    })
    .catch((err) => {
      if (signal.aborted) {
        console.log('SSE 连接已手动关闭')
      } else {
        console.error('SSE 连接错误:', err)
        onError?.(err)
      }
    })

  return {
    close: () => abortController.abort(),
  }
}
