import { onUnmounted, ref } from 'vue'
import { getChatMessagesService } from '@/api/agent'
import { useTokenStore } from '@/stores/token'
import { parseProposal, restoreDrafts, streamReply, type AssistantReply, type ChatPosition } from './chatStream'

interface ChatTask { messageId: string, conversationId: string, position?: ChatPosition }
interface HistoryMessage extends AssistantReply {
  id: string
  role: string
  createTime: string
}

/** 只记住当前标签页的编号和已消费位置。刷新后由服务端校验会话归属和返回生成状态。 */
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
    if (!response && reply.generationStatus && reply.generationStatus !== 'GENERATING') {
      sessionStorage.removeItem(key)
      return
    }
    active.value = messageId
    remember(conversationId)
    const saved = savedSession()
    const position = !response && saved.messageId === messageId && saved.conversationId === conversationId
      ? saved.position : undefined
    const checkpoint = (next?: ChatPosition) => {
      sessionStorage.setItem(key, JSON.stringify({ conversationId, messageId, position: next }))
    }
    checkpoint(position)
    const history = async () => {
      const result = await getChatMessagesService(conversationId)
      const saved = result.data?.find((item: HistoryMessage) => item.id === messageId)
      if (!saved) return
      return {
        content: saved.content, generationStatus: saved.generationStatus,
        proposal: parseProposal(saved.proposal),
        drafts: saved.drafts ? restoreDrafts(saved.drafts) : undefined
      }
    }
    try {
      await streamReply(messageId, response, reply, scroll, controller.signal, position, checkpoint, history)
      if (!controller.signal.aborted) sessionStorage.removeItem(key)
    } catch (error) {
      if (controller.signal.aborted) return
      const unavailable = error instanceof Error && /\((400|401|403|404|410)\)/.test(error.message)
      if (unavailable) sessionStorage.removeItem(key)
      try {
        const saved = await history()
        if (controller.signal.aborted) return
        if (saved?.proposal) reply.proposal = saved.proposal
        if (saved?.drafts) reply.drafts = saved.drafts
        if (saved?.generationStatus && saved.generationStatus !== 'GENERATING') {
          reply.content = saved.content || reply.content
          reply.generationStatus = saved.generationStatus
          sessionStorage.removeItem(key)
          return
        }
      } catch { /* 仍保留已经接收的文字 */ }
      reply.notice = unavailable ? '无法继续订阅，请检查会话记录' : '连接中断或服务繁忙，请稍后刷新重试'
    } finally {
      active.value = ''
      scroll()
    }
  }

  return { active, remember, savedSession, consume }
}
