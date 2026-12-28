const actions = {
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

export interface ChatStep {
  kind: keyof typeof actions
  state: 'RUNNING' | 'DONE' | 'EMPTY' | 'UNAVAILABLE'
}

/** 同一助手消息就是一次运行。只接受完整、有序且能延续原记录的公开快照。 */
export function parseProgress(raw: unknown, conversationId: string | undefined, messageId: string,
  previous?: ChatStep[]): ChatStep[] | undefined {
  if (!conversationId || !/^\d{1,19}$/.test(conversationId) || !/^\d{1,19}$/.test(messageId)) return
  try {
    const frame = typeof raw === 'string' ? JSON.parse(raw) : raw
    if (frame?.conversationId !== conversationId || frame?.messageId !== messageId) return
    const steps = frame.steps
    if (!Array.isArray(steps) || !steps.length || steps.length > 8 || steps.length < (previous?.length ?? 0)) return
    const result: ChatStep[] = []
    for (const [index, step] of steps.entries()) {
      const { kind, state } = step
      if (typeof kind !== 'string' || !Object.prototype.hasOwnProperty.call(actions, kind) ||
          !['RUNNING', 'DONE', 'EMPTY', 'UNAVAILABLE'].includes(state) ||
          (state === 'RUNNING' && index !== steps.length - 1)) return
      const prior = previous?.[index]
      if (prior && (kind !== prior.kind || (prior.state !== 'RUNNING' && state !== prior.state))) return
      result.push({ kind: kind as ChatStep['kind'], state })
    }
    return result
  } catch { return }
}

/** 仅合并相邻的同类结果，保留不同查询之间的先后顺序。 */
export function progressRows(steps: ChatStep[]) {
  const rows: (ChatStep & { count: number })[] = []
  for (const step of steps) {
    const last = rows[rows.length - 1]
    if (last && last.kind === step.kind && last.state === step.state) last.count++
    else rows.push({ ...step, count: 1 })
  }
  return rows.map(({ kind, state, count }) => {
    const action = actions[kind]
    const times = count > 1 || (state === 'DONE' && action.startsWith('查询')) ? ` ${count} 次` : ''
    const label = state === 'RUNNING' ? action
      : state === 'UNAVAILABLE' ? `${action}${times} · 暂不可用`
      : state === 'EMPTY' ? `${action}${times} · 无结果`
      : kind === 'KNOWLEDGE' ? `已搜索 ${count} 次资料` : `已${action}${times}`
    return { kind, state, label }
  })
}
