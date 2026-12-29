const actions = {
  THINKING: '思考',
  KNOWLEDGE: '搜索资料',
  ATTRACTIONS: '查询景点',
  HOTELS: '查询酒店',
  ROOMS: '查询房型信息',
  WEATHER: '查询天气',
  ORDERS: '查询订单',
  QUOTE: '准备酒店报价',
  CLOCK: '核对当前时间',
  PROFILE: '读取昵称',
  TRIP: '比较行程方案'
} as const

// 主题码只用于校验进度快照，不作为查询结果展示。
const topics = ['ROUTE', 'TRANSIT', 'TIME', 'BUDGET', 'LODGING', 'SIGHTS', 'WEATHER', 'FOOD', 'PACKING', 'TICKETS'] as const

export type Topic = typeof topics[number]

export interface StepDetail {
  subject?: string
  items: string[]
}

export interface ChatStep {
  kind: keyof typeof actions
  state: 'RUNNING' | 'DONE' | 'EMPTY' | 'UNAVAILABLE'
  topics?: Topic[]
  summary?: string
  elapsedMs?: number
  detail?: StepDetail
}

function validDuration(ms: number) {
  return Number.isInteger(ms) && ms >= 0 && ms <= 300000
}

function publicLabel(text: unknown): text is string {
  return typeof text === 'string' && !!text.trim() && Array.from(text).length <= 80 &&
    !/[<>\u0000-\u001f\u007f]|:\/\//.test(text)
}

const detailKinds = new Set(['ATTRACTIONS', 'HOTELS', 'ROOMS', 'WEATHER', 'KNOWLEDGE', 'TRIP', 'CLOCK'])

function parseAction(step: ChatStep, prior?: ChatStep): ChatStep | undefined {
  const { kind, state, elapsedMs, detail } = step
  const result: ChatStep = { kind, state }
  if (elapsedMs != null) {
    if (state === 'RUNNING' || !validDuration(elapsedMs)) return
    result.elapsedMs = elapsedMs
  }
  if (detail != null && detailKinds.has(kind)) {
    const { subject, items } = detail
    if (state !== 'DONE' || (subject != null && !publicLabel(subject)) ||
        !Array.isArray(items) || !items.length || items.length > 50 ||
        !items.every(publicLabel) || new Set(items).size !== items.length) return
    result.detail = subject ? { subject, items: [...items] } : { items: [...items] }
  }
  // 已结束的步骤不能被重连后到达的快照改写。
  if (prior && prior.state !== 'RUNNING' &&
      (prior.elapsedMs !== result.elapsedMs || prior.detail?.subject !== result.detail?.subject ||
        prior.detail?.items.length !== result.detail?.items.length ||
        prior.detail?.items.some((text, i) => result.detail?.items[i] !== text))) return
  return result
}

function parseThought(step: ChatStep, prior?: ChatStep): ChatStep | undefined {
  const { state, topics: list, elapsedMs, summary } = step
  if (!Array.isArray(list) || list.length > 3 || new Set(list).size !== list.length ||
      list.some(topic => !topics.includes(topic))) return
  if (prior?.topics?.some((topic, i) => list[i] !== topic)) return
  if (summary != null && (typeof summary !== 'string' || !summary.trim() || Array.from(summary).length > 150)) return
  if (prior?.summary && !summary?.startsWith(prior.summary)) return
  if (prior && prior.state !== 'RUNNING' &&
      (prior.elapsedMs !== elapsedMs || prior.topics?.length !== list.length || prior.summary !== (summary ?? undefined))) return
  const thought: ChatStep = { kind: 'THINKING', state, topics: list }
  if (summary) thought.summary = summary
  if (state === 'DONE') {
    if (elapsedMs == null || !validDuration(elapsedMs)) return
    return { ...thought, elapsedMs }
  }
  if (state !== 'EMPTY' && elapsedMs == null) return thought
}

/** 同一助手消息就是一次运行。只接受完整、有序且能延续原记录的公开快照。 */
export function parseProgress(raw: unknown, conversationId: string | undefined, messageId: string,
  previous?: ChatStep[]): ChatStep[] | undefined {
  if (!conversationId || !/^\d{1,19}$/.test(conversationId) || !/^\d{1,19}$/.test(messageId)) return
  try {
    const frame = typeof raw === 'string' ? JSON.parse(raw) : raw
    if (frame?.conversationId !== conversationId || frame?.messageId !== messageId) return
    const steps = frame.steps
    // 最多 8 次工具调用，每次调用前后可有思考，首段前还可重试一次。
    if (!Array.isArray(steps) || !steps.length || steps.length > 18 || steps.length < (previous?.length ?? 0)) return
    const result: ChatStep[] = []
    let actionsSeen = 0
    for (const [index, step] of steps.entries()) {
      const { kind, state } = step
      if (typeof kind !== 'string' || !Object.prototype.hasOwnProperty.call(actions, kind) ||
          !['RUNNING', 'DONE', 'EMPTY', 'UNAVAILABLE'].includes(state) ||
          (state === 'RUNNING' && index !== steps.length - 1)) return
      const prior = previous?.[index]
      if (prior && (kind !== prior.kind || (prior.state !== 'RUNNING' && state !== prior.state))) return
      if (kind === 'THINKING') {
        const last = result[index - 1]
        // 首轮可能在思考结束、工具参数还未收齐时断线，重试会紧接着产生第二轮思考。
        if (last?.kind === 'THINKING' && index !== 1) return
        if (state === 'UNAVAILABLE' && index !== 0) return
        const thought = parseThought(step, prior)
        if (!thought) return
        result.push(thought)
      } else {
        if (++actionsSeen > 8) return
        const action = parseAction(step, prior)
        if (!action) return
        result.push(action)
      }
    }
    return result
  } catch { return }
}

export function thinkingTime(ms: number) {
  if (ms === 0) return '不足 1 毫秒'
  return ms < 1000 ? `${ms} 毫秒` : `${ms / 1000} 秒`
}

function actionLabel(kind: Exclude<ChatStep['kind'], 'THINKING'>, subject: string) {
  switch (kind) {
    case 'ATTRACTIONS': return `查询${subject}景点`
    case 'HOTELS': return `查询${subject}酒店`
    case 'ROOMS': return subject ? `查询${subject}的房型` : actions.ROOMS
    case 'WEATHER': return `查询${subject}天气`
    case 'KNOWLEDGE': return `搜索${subject}资料`
    case 'TRIP': return `比较${subject}行程方案`
    default: return actions[kind]
  }
}

/** 只有旧版本不带详情和耗时的相邻同类步骤才合并。 */
export function progressRows(steps: ChatStep[]) {
  const rows: (ChatStep & { count: number })[] = []
  for (const step of steps) {
    const last = rows[rows.length - 1]
    if (last && step.kind !== 'THINKING' && last.kind === step.kind && last.state === step.state &&
        !last.detail && !step.detail && last.elapsedMs == null && step.elapsedMs == null) last.count++
    else rows.push({ ...step, count: 1 })
  }
  return rows.map(({ kind, state, count, elapsedMs, summary, detail }) => {
    if (kind === 'THINKING') {
      const label = state === 'DONE' ? `已完成思考 · ${thinkingTime(elapsedMs!)}`
        : state === 'UNAVAILABLE' ? '思考中断，已重试' : actions.THINKING
      return { kind, state, label, summary }
    }
    const action = actionLabel(kind, detail?.subject ?? '')
    const times = count > 1 || (!detail && state === 'DONE' && action.startsWith('查询')) ? ` ${count} 次` : ''
    const label = state === 'RUNNING' ? action
      : state === 'UNAVAILABLE' ? `${action}${times} · 暂不可用`
      : state === 'EMPTY' ? `${action}${times} · 无结果`
      : kind === 'KNOWLEDGE' && !detail ? `已搜索 ${count} 次资料` : `已${action}${times}`
    return { kind, state, label, items: detail?.items, duration: elapsedMs == null ? undefined : thinkingTime(elapsedMs) }
  })
}
