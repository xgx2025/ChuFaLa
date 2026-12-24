import dayjs from 'dayjs'

export interface PlanRequest {
  constraints?: {
    pace: string, group: string, transport: string, maxWalkKm?: number | null,
    mustVisit: string[], avoid: string[], continuousStay: boolean
  }
  destination: string
  startDate: string
  dayNum: number
  people: number
  preferences: string[]
  budget: number
  roomCount: number
  checkIn: string
  checkOut: string
}

export function lastTravelDate(start: string, days: number) {
  return start && days ? dayjs(start).add(days - 1, 'day').format('YYYY-MM-DD') : ''
}

export function validatePlan(plan: PlanRequest) {
  const integer = (value: number, max: number) => Number.isInteger(value) && value >= 1 && value <= max
  if (!plan.destination.trim()) return '请先填写目的地'
  if (!integer(plan.dayNum, 14) || !integer(plan.people, 30)) return '请选择 1–14 天、1–30 人'
  if (!integer(plan.roomCount, plan.people)) return '房间数应在 1 和同行人数之间'
  if (![plan.startDate, plan.checkIn, plan.checkOut].every(date =>
    date && dayjs(date).format('YYYY-MM-DD') === date)) return '请选择出发、入住和退房日期'
  if (plan.checkIn < plan.startDate || plan.checkOut < plan.checkIn ||
      plan.checkOut > lastTravelDate(plan.startDate, plan.dayNum)) return '入住和退房须在行程内，退房不能早于入住'
}

export interface BudgetSummary {
  total: number
  breakdown?: { category: string, amount: number | null, percentage?: number }[]
  missing?: string[]
  estimateNote?: string
  roomNights?: number
  hotelAdjusted?: boolean
  overBudget?: number
}

export const knownPrice = (amount: number | null | undefined): amount is number =>
  amount != null && Number.isFinite(amount) && amount >= 0

export const hasMissingCosts = (summary: BudgetSummary) =>
  !!summary.missing?.length || !!summary.breakdown?.some(item => !knownPrice(item.amount))

export const budgetLabel = (summary: BudgetSummary) =>
  hasMissingCosts(summary) ? '已知小计' : Array.isArray(summary.missing) ? '完整估算' : '费用估算'

export const budgetExcess = (summary: BudgetSummary, limit?: number) =>
  summary.overBudget ?? (knownPrice(limit) ? Math.max(0, Math.round((summary.total - limit) * 100) / 100) : 0)

export function budgetComparison(summary: BudgetSummary, limit?: number) {
  const excess = budgetExcess(summary, limit)
  if (excess > 0) return '已知超额 ¥' + excess.toLocaleString('zh-CN')
  if (hasMissingCosts(summary)) return '费用尚未算全'
  if (!knownPrice(limit) || !Array.isArray(summary.missing)) return ''
  const difference = Math.round((summary.total - limit) * 100) / 100
  return difference === 0 ? '符合预算' : '预算结余 ¥' + (-difference).toLocaleString('zh-CN')
}
