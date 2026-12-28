import { useTokenStore } from '@/stores/token'
import { readSse } from './sse'
import { parseProgress, type ChatStep } from './chatProgress'
import { completedPhotos, type ChatPhoto } from './chatPhotos'

export type ChatStreamEvent = 'ready' | 'progress' | 'delta' | 'bookingDraft' | 'tripProposal' | 'complete' | 'failed' | 'cancelled'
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

interface Stop {
  id: string
  name: string
  start: string
  end: string
  distance?: string
  transitMinutes?: number
  restMinutes: number
  price?: number
}
interface Summary { stops: Stop[], hotels: string[], total: number, missing: string[] }
export interface TripProposal {
  proposalId: string
  planId: string
  baseVersion: number
  status: 'PENDING' | 'APPLIED' | 'REJECTED' | 'UNDONE'
  appliedVersion?: number
  undoneVersion?: number
  diff: { day: number, before: Summary, after: Summary }
}

export function parseProposal(raw: unknown): TripProposal | undefined {
  try {
    const card = typeof raw === 'string' ? JSON.parse(raw) : raw as TripProposal
    if (!card || typeof card.planId !== 'string' || !/^\d{1,19}$/.test(card.planId)
      || typeof card.proposalId !== 'string' || !/^[\da-f-]{36}$/.test(card.proposalId)
      || !Number.isSafeInteger(card.baseVersion) || card.baseVersion < 1
      || !['PENDING', 'APPLIED', 'REJECTED', 'UNDONE'].includes(card.status)
      || !Number.isInteger(card.diff?.day) || card.diff.day < 1 || card.diff.day > 14) return
    for (const view of [card.diff.before, card.diff.after]) {
      if (!Number.isFinite(view.total) || !Array.isArray(view.stops) || !view.stops.length ||
          !Array.isArray(view.hotels) || !Array.isArray(view.missing) ||
          view.stops.some((stop: Stop) => !stop.name || !stop.start || !stop.end)) return
    }
    return card
  } catch { return }
}

export interface AssistantReply {
  conversationId?: string
  progress?: ChatStep[]
  photos?: ChatPhoto[]
  connection?: 'reconnecting' | 'disconnected'
  stopping?: boolean
  proposal?: TripProposal
  content: string
  generationStatus?: GenerationStatus
  drafts?: BookingDraft[]
  notice?: string
}

export interface ChatPosition {
  cursor: string
  characters: number
}

export interface ChatStreamHandlers {
  onEvent: (event: ChatStreamEvent, data: string) => void | false
  onReconnect?: (pending: boolean) => void
  onCursor?: (id: string) => void
  signal?: AbortSignal
}

const pause = (ms: number) => new Promise(resolve => setTimeout(resolve, ms))
const events = new Set(['ready', 'progress', 'delta', 'bookingDraft', 'tripProposal', 'complete', 'failed', 'cancelled'])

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

/** 历史消息可带已确认的订单号。只信任接口返回的摘要，正文没有生成卡片的权限。 */
export function restoreDrafts(rows: unknown): BookingDraft[] {
  const cards = new Map<string, BookingDraft>()
  if (Array.isArray(rows)) {
    for (const row of rows) {
      const draft = parseDraft(typeof row === 'string' ? row : JSON.stringify(row))
      if (!draft) continue
      if (typeof row?.orderId === 'string' && /^\d+$/.test(row.orderId)) draft.orderId = row.orderId
      if (draft.orderId || !cards.has(draft.draftId)) cards.set(draft.draftId, draft)
    }
  }
  return [...cards.values()]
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
      handlers.onReconnect?.(false)
      const terminal = await readSse(response.body, (raw, event, id) => {
        if (signal?.aborted) return true
        if (!events.has(event)) return
        if (event === 'progress' && !/^[1-9]\d{0,17}$/.test(id)) return
        if (id && /^\d+$/.test(id) && cursor && BigInt(id) <= BigInt(cursor)) return
        let data = raw
        try {
          const parsed = JSON.parse(raw)
          if (typeof parsed === 'string') data = parsed
        } catch { /* 兼容纯文本增量 */ }
        if (handlers.onEvent(event as ChatStreamEvent, data) === false) return
        if (/^\d+$/.test(id)) {
          cursor = id
          handlers.onCursor?.(cursor)
        }
        return event === 'complete' || event === 'failed' || event === 'cancelled'
      }, signal)
      if (terminal) return
    } catch (error) {
      if (signal?.aborted) return
      if (response && [400, 401, 403, 404, 410, 429, 503].includes(response.status)) throw error
    }
    if (signal?.aborted) return
    response = null
    retries = previous === cursor ? retries + 1 : 0
    if (retries > 6) throw new Error('聊天连接反复中断')
    handlers.onReconnect?.(true)
    await pause(Math.min(1000 * 2 ** retries, 10000))
  }
}

/** 两个入口使用相同的终态和草稿处理。只合并文字刷新，不延迟确认卡和终态。 */
export async function streamReply(
  messageId: string, response: Response | null, reply: AssistantReply,
  scroll: () => void, signal: AbortSignal,
  position?: ChatPosition, remember?: (next: ChatPosition) => void,
  history?: () => Promise<AssistantReply | undefined>, idleMs = 15000
) {
  // 落库与发布不是同一个事务。长时间收不到新帧时，只核对原消息，不重新发送问题。
  const subscription = new AbortController()
  const detach = () => subscription.abort()
  signal.addEventListener('abort', detach, { once: true })
  if (signal.aborted) detach()
  let check: ReturnType<typeof setTimeout> | undefined
  let version = 0
  const schedule = () => {
    clearTimeout(check)
    if (!history || subscription.signal.aborted) return
    const current = ++version
    check = setTimeout(async () => {
      const saved = await history().catch(() => undefined)
      if (subscription.signal.aborted || current !== version || reply.generationStatus !== 'GENERATING') return
      if (!saved?.generationStatus || saved.generationStatus === 'GENERATING') {
        schedule()
        return
      }
      reply.content = saved.content || reply.content
      reply.generationStatus = saved.generationStatus
      if (saved.progress) reply.progress = saved.progress
      if (saved.photos) reply.photos = saved.photos
      if (saved.drafts) reply.drafts = saved.drafts
      if (saved.proposal) reply.proposal = saved.proposal
      if (saved.generationStatus === 'FAILED') reply.notice = '回复中断，请稍后重试'
      detach()
      scroll()
    }, idleMs)
  }
  const savedText = response ? '' : reply.content
  // Java persists the text before publishing a delta. Reuse only the prefix consumed by this tab.
  const resume = position && /^\d+$/.test(position.cursor) && Number.isSafeInteger(position.characters)
    && position.characters >= 0 && position.characters <= (savedText?.length ?? 0) ? position : undefined
  let text = resume ? savedText.slice(0, resume.characters) : ''
  let timer: ReturnType<typeof setTimeout> | undefined
  const flush = () => {
    clearTimeout(timer)
    timer = undefined
    if (subscription.signal.aborted) return
    reply.content = savedText?.startsWith(text) ? savedText : text
    scroll()
  }
  reply.generationStatus = 'GENERATING'
  schedule()
  try {
    await followChatStream(messageId, response, {
      signal: subscription.signal,
      onReconnect(pending) {
        if (pending) reply.connection = 'reconnecting'
        else delete reply.connection
      },
      onCursor(cursor) {
        remember?.({ cursor, characters: text.length })
        schedule()
      },
      onEvent(event, data) {
        if (event === 'ready') return
        if (event === 'delta') {
          text += data
          timer ??= setTimeout(flush, 80)
          return
        }
        if (event === 'progress') {
          const next = parseProgress(data, reply.conversationId, messageId, reply.progress)
          if (!next) return false
          reply.progress = next
        } else if (event === 'tripProposal') {
          const proposal = parseProposal(data)
          if (!proposal) reply.notice = '行程差异不完整，请重新比较'
          else if (!reply.proposal) reply.proposal = proposal
        } else if (event === 'bookingDraft') {
          const draft = parseDraft(data)
          if (!draft) reply.notice = '报价信息不完整，请重新询价'
          else if (!reply.drafts?.some(item => item.draftId === draft.draftId)) {
            reply.drafts ??= []
            reply.drafts.push(draft)
          }
        } else {
          reply.generationStatus = event === 'cancelled' ? 'CANCELLED' : event === 'failed' ? 'FAILED' : 'COMPLETED'
          if (event === 'complete') {
            const photos = completedPhotos(data, reply.conversationId, messageId)
            if (photos) reply.photos = photos
          }
          if (event === 'failed') reply.notice = '回复中断，请稍后重试'
        }
        flush()
      }
    }, resume?.cursor)
  } finally {
    flush()
    clearTimeout(check)
    signal.removeEventListener('abort', detach)
    detach()
  }
}
