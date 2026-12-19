import { onUnmounted, ref } from 'vue'
import { getChatMessagesService } from '@/api/agent'
import { useTokenStore } from '@/stores/token'
import { streamReply, type AssistantReply } from './chatStream'

interface ChatTask { messageId: string, conversationId: string }
interface HistoryMessage extends AssistantReply {
  id: string
  role: string
  createTime: string
}

/** 只记住当前标签页的编号。刷新后由服务端校验会话归属和返回生成状态。 */
export function useChatReply(key: string, scroll: () => void) {
  const token = useTokenStore()
  const active = ref('')
  const sessionKey = key + ':session'
  const controller = new AbortController()
  onUnmounted(() => controller.abort())

  function remember(id?: string) {
    if (id) sessionStorage.setItem(sessionKey, id)
    else sessionStorage.removeItem(sessionKey)
  }

  function savedSession() {
    if (!token.accessToken) return {}
    let task: ChatTask | null = null
    try { task = JSON.parse(sessionStorage.getItem(key) || 'null') }
    catch { sessionStorage.removeItem(key) }
    if (task?.conversationId && task.messageId) return task
    return { conversationId: sessionStorage.getItem(sessionKey), messageId: undefined }
  }

  async function consume(task: ChatTask, reply: AssistantReply, response: Response | null = null) {
    const { conversationId, messageId } = task
    active.value = messageId
    remember(conversationId)
    sessionStorage.setItem(key, JSON.stringify(task))
    try {
      await streamReply(messageId, response, reply, scroll, controller.signal)
      if (!controller.signal.aborted) sessionStorage.removeItem(key)
    } catch (error) {
      if (controller.signal.aborted) return
      const unavailable = error instanceof Error && /\((401|403|404)\)/.test(error.message)
      if (unavailable) sessionStorage.removeItem(key)
      try {
        const result = await getChatMessagesService(conversationId)
        const saved = result.data?.find((item: HistoryMessage) => item.id === messageId)
        if (saved?.generationStatus && saved.generationStatus !== 'GENERATING') {
          reply.content = saved.content || reply.content
          reply.generationStatus = saved.generationStatus
          sessionStorage.removeItem(key)
          return
        }
      } catch { /* 仍保留已经接收的文字 */ }
      reply.notice = unavailable ? '无法继续订阅，请检查会话记录' : '连接中断，请刷新页面恢复'
    } finally {
      active.value = ''
      scroll()
    }
  }

  return { active, remember, savedSession, consume }
}
