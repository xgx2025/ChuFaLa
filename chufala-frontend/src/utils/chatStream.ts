import { useTokenStore } from '@/stores/token'
import { readSse } from './sse'

export type ChatStreamEvent = 'ready' | 'delta' | 'bookingDraft' | 'complete' | 'failed' | 'cancelled'
export type GenerationStatus = 'GENERATING' | 'COMPLETED' | 'FAILED' | 'CANCELLED'

export interface BookingDraft {
  draftId: string
  hotelId: string
  roomTypeId: string
  roomType: string
  checkIn: string
  checkOut: string
  roomCount: number
  totalPrice: number
  expiresAt: number
  invalid?: boolean
  orderId?: string
  submitting?: boolean
  retry?: boolean
}

export interface AssistantReply {
  content: string
  generationStatus?: GenerationStatus
  drafts?: BookingDraft[]
  notice?: string
}

export interface ChatStreamHandlers {
  onEvent: (event: ChatStreamEvent, data: string) => void
  onCursor?: (id: string) => void
  signal?: AbortSignal
}

const pause = (ms: number) => new Promise(resolve => setTimeout(resolve, ms))
const events = new Set(['ready', 'delta', 'bookingDraft', 'complete', 'failed', 'cancelled'])

/** Java 将工具的 JSON 摘要作为字符串再次编码，只接受事件中的报价字段。 */
export function parseDraft(raw: string): BookingDraft | undefined {
  try {
    const draft = JSON.parse(raw)
    const { draftId, hotelId, roomTypeId, roomType, checkIn, checkOut, roomCount, totalPrice, expiresAt } = draft
    if (typeof draftId !== 'string' || !/^[\w-]{1,100}$/.test(draftId) ||
        ![hotelId, roomTypeId].every(id => typeof id === 'string' && /^\d+$/.test(id)) ||
        typeof roomType !== 'string' || !roomType.trim() ||
        ![checkIn, checkOut].every(d => /^\d{4}-\d{2}-\d{2}$/.test(d)) || checkOut <= checkIn ||
        !Number.isSafeInteger(roomCount) || roomCount < 1 || !Number.isFinite(totalPrice) || totalPrice < 0 ||
        !Number.isSafeInteger(expiresAt)) return
    return { draftId, hotelId, roomTypeId, roomType, checkIn, checkOut, roomCount, totalPrice, expiresAt }
  } catch { return }
}

export async function followChatStream(
  messageId: string,
  initialResponse: Response | null,
  handlers: ChatStreamHandlers,
  initialCursor = ''
): Promise<void> {
  let response = initialResponse
  let cursor = /^\d+$/.test(initialCursor) ? initialCursor : ''
  let retries = 0
  const { signal } = handlers
  while (!signal?.aborted) {
    const previous = cursor
    try {
      response ??= await fetch(`/api/agent/chat/stream/${encodeURIComponent(messageId)}`, {
        signal,
        headers: {
          Authorization: `Bearer ${useTokenStore().accessToken}`,
          Accept: 'text/event-stream',
          ...(cursor ? { 'Last-Event-ID': cursor } : {})
        }
      })
      if (!response.ok || !response.body) throw new Error(`聊天流不可用 (${response.status})`)
      const terminal = await readSse(response.body, (raw, event, id) => {
        if (signal?.aborted) return true
        if (!events.has(event)) return
        if (id && /^\d+$/.test(id) && cursor && BigInt(id) <= BigInt(cursor)) return
        let data = raw
        try {
          const parsed = JSON.parse(raw)
          if (typeof parsed === 'string') data = parsed
        } catch { /* 兼容纯文本增量 */ }
        handlers.onEvent(event as ChatStreamEvent, data)
        if (/^\d+$/.test(id)) {
          cursor = id
          handlers.onCursor?.(cursor)
        }
        return event === 'complete' || event === 'failed' || event === 'cancelled'
      })
      if (terminal) return
    } catch (error) {
      if (signal?.aborted) return
      if (response && [401, 403, 404, 429].includes(response.status)) throw error
    }
    response = null
    retries = previous === cursor ? retries + 1 : 0
    if (retries > 6) throw new Error('聊天连接反复中断')
    await pause(Math.min(1000 * 2 ** retries, 10000))
  }
}

/** 两个入口使用相同的终态和草稿处理。只合并文字刷新，不延迟确认卡和终态。 */
export async function streamReply(
  messageId: string, response: Response | null, reply: AssistantReply,
  scroll: () => void, signal: AbortSignal
) {
  let text = ''
  let timer: ReturnType<typeof setTimeout> | undefined
  const flush = () => {
    clearTimeout(timer)
    timer = undefined
    if (signal.aborted) return
    reply.content = text
    scroll()
  }
  reply.generationStatus = 'GENERATING'
  try {
    await followChatStream(messageId, response, {
      signal,
      onEvent(event, data) {
        if (event === 'ready') return
        if (event === 'delta') {
          text += data
          timer ??= setTimeout(flush, 80)
          return
        }
        if (event === 'bookingDraft') {
          const draft = parseDraft(data)
          if (!draft) reply.notice = '报价信息不完整，请重新询价'
          else if (!reply.drafts?.some(item => item.draftId === draft.draftId)) {
            reply.drafts ??= []
            reply.drafts.push(draft)
          }
        } else {
          reply.generationStatus = event === 'cancelled' ? 'CANCELLED' : event === 'failed' ? 'FAILED' : 'COMPLETED'
          if (event === 'failed') reply.notice = data || '回复中断，请稍后重试'
        }
        flush()
      }
    })
  } finally {
    flush()
  }
}
