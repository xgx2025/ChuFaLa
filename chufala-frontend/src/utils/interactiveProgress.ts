import { interactiveContract as contract, type PlanSnapshot } from '@/api/interactivePlan'

export const labels = {
  QUEUED: '已受理，等待处理', RUNNING: '正在规划', WAITING_CHOICE: '待选择', WAITING_FINAL: '待确认',
  SAVING: '正在保存', RECONCILING: '等待核对', COMPLETED: '已保存', CANCELLED: '已取消',
  FAILED: '规划失败', EXPIRED: '已过期'
} satisfies Record<PlanSnapshot['status'], string>

export const active = (s: PlanSnapshot['status']) => ['RUNNING', 'QUEUED', 'SAVING'].includes(s)
export const pending = (s: PlanSnapshot['status']) => active(s) || s.startsWith('WAITING_') || s === 'RECONCILING'

/** 只有权威快照允许跨过断档。重复帧不会重置静默计时。 */
export function nextFrame(current: PlanSnapshot, text: string, event?: string, id?: string) {
  const frame = { event, data: JSON.parse(text) as unknown }
  if (!contract.PlanEvent(frame) || frame.data.taskId !== current.taskId || id !== frame.data.eventSeq)
    throw new Error('事件与当前规划不匹配')
  const seq = BigInt(frame.data.eventSeq)
  const previous = BigInt(current.eventSeq)
  if (seq <= previous) return
  if (event !== 'snapshot' && seq !== previous + 1n) throw new Error('事件序号不连续')
  return frame.data
}
