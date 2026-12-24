import { knownPrice, type BudgetSummary } from './plan'

const yuan = new Intl.NumberFormat('zh-CN', { minimumFractionDigits: 2, maximumFractionDigits: 2 })
export const money = (amount: number) =>
  '¥' + (Number.isInteger(amount) ? amount.toLocaleString('zh-CN') : yuan.format(amount))

export function percent(ratio: number) {
  if (ratio > 0 && ratio < 0.001) return '<0.1%'
  if (ratio < 1 && ratio > 0.999) return '>99.9%'
  if (ratio > 1 && ratio < 1.001) return '>100%'
  return (Math.round(ratio * 1000) / 10).toLocaleString('zh-CN') + '%'
}

export function budgetUsage(total: number, limit?: number) {
  if (!knownPrice(limit) || !limit || !knownPrice(total)) return null
  return { width: Math.min(100, total / limit * 100) + '%', label: percent(total / limit) }
}

export function costRows(summary: BudgetSummary) {
  // 用分核对历史行程的分项，避免将不完整的明细强行归一到 100%。
  const rows = (summary.breakdown ?? []).map(({ category, amount }) => ({
    name: category?.trim() || '其他费用',
    amount: knownPrice(amount) ? amount : null,
  })).sort((a, b) => (b.amount ?? -1) - (a.amount ?? -1))
  const total = Math.round(summary.total * 100)
  const sum = rows.reduce((value, row) => value + Math.round((row.amount ?? 0) * 100), 0)
  return rows.map(row => ({
    ...row,
    ratio: total > 0 && sum === total && row.amount != null ? Math.round(row.amount * 100) / total : null,
  }))
}
