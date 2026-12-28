import { onUnmounted, ref, watch } from 'vue'
import { getChatMessagesService } from '@/api/agent'
import { useTokenStore } from '@/stores/token'
import { parseProgress } from './chatProgress'
import { historyPhotos } from './chatPhotos'
import { parseProposal, restoreDrafts, streamReply, type AssistantReply, type ChatPosition } from './chatStream'

interface ChatTask { messageId: string, conversationId: string, position?: ChatPosition }
export interface HistoryMessage extends Omit<AssistantReply, 'progress'> {
  progress?: unknown
  id: string
  role: string
  createTime: string
}

export function restoreReply(row: HistoryMessage, conversationId: string): AssistantReply {
  const assistant = row.role === 'assistant' && (!row.conversationId || row.conversationId === conversationId)
  return {
    content: row.content || '',
    generationStatus: row.generationStatus,
    progress: assistant ? parseProgress(row.progress, conversationId, row.id) : undefined,
    photos: historyPhotos(row, conversationId),
    proposal: parseProposal(row.proposal),
    drafts: row.drafts ? restoreDrafts(row.drafts) : undefined
  }
}

/** 只记住当前标签页的编号和已消费位置。刷新后由服务端校验会话归属和返回生成状态。 */
export function useChatReply(key: string, scroll: () => void) {
  const token = useTokenStore()
  const active = ref('')
  const sessionKey = key + ':session'
  const controller = new AbortController()
  watch(() => token.session, () => controller.abort(), { flush: 'sync' })
  onUnmounted(() => controller.abort())

  function remember(id?: string) {
    if (controller.signal.aborted) return
    if (savedSession().conversationId !== id) sessionStorage.removeItem(key)
    if (id) sessionStorage.setItem(sessionKey, id)
    else sessionStorage.removeItem(sessionKey)
  }

  function savedSession() {
    if (!token.accessToken || controller.signal.aborted) return {}
    let task: ChatTask | null = null
    try { task = JSON.parse(sessionStorage.getItem(key) || 'null') }
    catch { sessionStorage.removeItem(key) }
    const valid = (id: unknown) => typeof id === 'string' && /^\d{1,19}$/.test(id)
    if (task && valid(task.conversationId) && valid(task.messageId)) return task
    const id = sessionStorage.getItem(sessionKey)
    return { conversationId: valid(id) ? id : undefined, messageId: undefined }
  }

  async function consume(task: ChatTask, reply: AssistantReply, response: Response | null = null) {
    if (controller.signal.aborted) {
      await response?.body?.cancel().catch(() => {})
      return
    }
    const { conversationId, messageId } = task
    if (!response && reply.generationStatus !== 'GENERATING') {
      sessionStorage.removeItem(key)
      return
    }
    reply.conversationId = conversationId
    delete reply.connection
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
      const saved = result.data?.find((item: HistoryMessage) => item.id === messageId &&
        item.role === 'assistant' && (!item.conversationId || item.conversationId === conversationId))
      if (!saved) return
      return restoreReply(saved, conversationId)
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
        if (saved?.progress) reply.progress = saved.progress
        if (saved?.photos) reply.photos = saved.photos
        if (saved?.generationStatus && saved.generationStatus !== 'GENERATING') {
          reply.content = saved.content || reply.content
          reply.generationStatus = saved.generationStatus
          sessionStorage.removeItem(key)
          return
        }
      } catch { /* 仍保留已经接收的文字 */ }
      reply.connection = 'disconnected'
      reply.notice = unavailable ? '无法继续订阅，请检查会话记录' : '连接中断或服务繁忙，请稍后刷新重试'
    } finally {
      active.value = ''
      scroll()
    }
  }

  return { active, remember, savedSession, consume }
}
