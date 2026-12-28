// 浏览器契约与 HTTP 分离，流式帧、回放样例和普通请求共用运行时校验。
type Guard<T> = (input: unknown) => input is T
type Value<G> = G extends Guard<infer T> ? T : never
type Fields = Record<string, Guard<unknown>>
type RequiredFields<F extends Fields> = { [K in keyof F]: Value<F[K]> }

function object<F extends Fields, O extends Fields = {}>(fields: F, optional?: O) {
  type Parsed = RequiredFields<F> & Partial<RequiredFields<O>>
  return (value: unknown): value is Parsed => {
    if (typeof value !== 'object' || !value || Array.isArray(value)) return false
    const record = value as Record<string, unknown>
    const own = (target: object, key: string) => Object.prototype.hasOwnProperty.call(target, key)
    return Object.entries(fields).every(([key, valid]) => own(record, key) && valid(record[key])) &&
      Object.keys(record).every(key => own(fields, key) ||
        (!!optional && own(optional, key) && optional[key]!(record[key])))
  }
}

function refine<T>(guard: Guard<T>, test: (value: T) => boolean): Guard<T> {
  return (value): value is T => guard(value) && test(value)
}

function literal<const T extends readonly (string | number | boolean)[]>(...values: T) {
  return (value: unknown): value is T[number] => values.some(item => item === value)
}

const array = <T>(guard: Guard<T>, max = Infinity) =>
  (value: unknown): value is T[] => Array.isArray(value) && value.length <= max && value.every(guard)
const nullable = <T>(guard: Guard<T>) =>
  (value: unknown): value is T | null => value === null || guard(value)
const integer = (min: number, max = Number.MAX_SAFE_INTEGER) =>
  (value: unknown): value is number =>
    typeof value === 'number' && Number.isSafeInteger(value) && value >= min && value <= max
const text = (value: unknown): value is string => typeof value === 'string' && !!value.trim()
const bool = (value: unknown): value is boolean => typeof value === 'boolean'
const uuid = refine(text, s => /^[a-f0-9]{8}-(?:[a-f0-9]{4}-){3}[a-f0-9]{12}$/.test(s))
export const isPlanKey = uuid
const id = refine(text, s => /^[0-9]{1,19}$/.test(s))
const seq = refine(text, s => /^(0|[1-9][0-9]{0,18})$/.test(s))
const date = refine(text, s => /^\d{4}-\d\d-\d\d$/.test(s) && Number.isFinite(Date.parse(s)) &&
  new Date(s).toISOString().slice(0, 10) === s)
const instant = refine(text, s => /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,9})?Z$/.test(s) &&
  Number.isFinite(Date.parse(s)) && date(s.slice(0, 10)) && s.slice(11, 13) < '24')
const cents = integer(0)
const limit = integer(0, 9999999900)
const version = integer(1, 2147483647)
const yuan = (v: unknown): v is number => typeof v === 'number' && v >= 0 && v <= 99999999 &&
  Math.round(v * 100) / 100 === v
const names = array(refine(text, s => s.length <= 50), 12)
const rules = refine(object({}, {
  pace: literal('标准', '轻松', '紧凑'), group: literal('普通', '亲子', '长者'),
  transport: literal('公交', '步行', '驾车'), continuousStay: bool, mustVisit: names, avoid: names,
  maxWalkKm: nullable((v: unknown): v is number => typeof v === 'number' && v > 0 && v <= 100)
}), r => (r.maxWalkKm == null || r.transport === '步行') &&
  !r.mustVisit?.some(name => r.avoid?.some(other => name.trim() === other.trim())))

const form = refine(object({
  destination: refine(text, s => s.length <= 50), startDate: date, dayNum: integer(1, 14),
  people: integer(1, 30), roomCount: integer(1, 30), checkIn: date, checkOut: date, budget: yuan,
  preferences: array(refine(text, s => s.length <= 32), 12)
}, { constraints: rules }), p => p.roomCount <= p.people && p.startDate <= p.checkIn &&
  p.checkIn <= p.checkOut && Date.parse(p.checkOut) - Date.parse(p.startDate) < p.dayNum * 86400000)

const create = object({ requestId: uuid, plan: form, budgetConfirmed: literal(true) })
const decision = object({
  requestId: uuid, interactionId: uuid, baseDraftVersion: version, optionId: uuid, confirmed: literal(true)
})
const workflowVersion = literal('budget-lg-v1')
const status = literal('QUEUED', 'RUNNING', 'WAITING_CHOICE', 'WAITING_FINAL', 'SAVING',
  'RECONCILING', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED')
const scope = literal('GROUP_TOTAL')
const currency = literal('CNY')
const estimate = refine(object({
  currency, scope, limitCents: limit, totalCents: cents, overBudgetCents: cents,
  ticketsCents: cents, lodgingCents: cents, transportCents: cents, mealsCents: cents,
  roomNights: integer(0, 390), missing: array(text), excluded: array(text), estimatedAt: instant, basis: text
}), e => e.excluded.length > 0 &&
  e.totalCents === e.ticketsCents + e.lodgingCents + e.transportCents + e.mealsCents &&
  e.overBudgetCents === Math.max(0, e.totalCents - e.limitCents))

const change = refine(object({
  direction: literal('lodging', 'tickets'), day: integer(1, 14), before: id, after: id, savingsCents: integer(1)
}), c => c.before !== c.after)
const option = object({ optionId: uuid, change: nullable(change), estimatedCents: cents, description: text })
const task = { taskId: uuid, eventSeq: seq }
const refreshDiff = refine(object({
  previousDraftVersion: version, previousTotalCents: cents,
  sources: array(literal('nightly_room', 'attractions', 'hotels', 'estimates', 'weather'), 5)
}), r => r.sources.length > 0 && new Set(r.sources).size === r.sources.length)
const snapshot = refine(object({
  ...task, workflowVersion, status,
  stage: literal('FetchCandidates', 'PlanItinerary', 'WeatherInquiry', 'DistanceCalculation',
    'RecommendHotel', 'Budget', 'Save'),
  draftVersion: integer(0, 2147483647), revisionCount: integer(0, 2), maxRevisions: literal(2),
  actions: array(literal('decide', 'cancel'), 2), expiresAt: nullable(instant), interactionId: nullable(uuid),
  reason: nullable(literal('over_budget', 'limit', 'missing', 'no_savings', 'price_changed')), refresh: nullable(refreshDiff),
  estimate: nullable(estimate), options: array(option, 2), planId: nullable(id), version: nullable(version)
}), s => {
  const waiting = s.status === 'WAITING_CHOICE' || s.status === 'WAITING_FINAL'
  const completed = s.status === 'COMPLETED'
  if (completed !== !!s.planId || completed !== !!s.version ||
    ((completed || waiting || s.revisionCount > 0) && s.draftVersion <= s.revisionCount)) return false
  if (!waiting) {
    const cancel = s.status === 'RUNNING' || s.status === 'QUEUED'
    return !s.interactionId && !s.expiresAt && !s.reason && !s.refresh && !s.estimate &&
      !s.options.length && s.actions.join() === (cancel ? 'cancel' : '')
  }
  if (s.refresh && (s.refresh.previousDraftVersion !== s.draftVersion - 1 ||
    s.refresh.previousDraftVersion <= s.revisionCount)) return false
  const { estimate: e, options } = s
  if (!s.expiresAt || !s.interactionId || !e || s.stage !== 'Budget' ||
    s.actions.join() !== 'decide,cancel' || !options.length ||
    new Set(options.map(o => o.optionId)).size !== options.length ||
    options.some(o => o.estimatedCents !== e.totalCents - (o.change?.savingsCents ?? 0))) return false
  if (s.status === 'WAITING_CHOICE') {
    return s.reason === 'over_budget' && s.revisionCount < 2 && e.overBudgetCents > 0 &&
      options.every(o => o.change !== null) &&
      new Set(options.map(o => o.change?.direction)).size === options.length
  }
  const reason = e.overBudgetCents ? (s.revisionCount === 2 ? 'limit' : 'no_savings')
    : e.missing.length ? 'missing' : 'price_changed'
  return s.reason === reason && (reason !== 'price_changed' || !!s.refresh) &&
    options.length === 1 && options[0]?.change === null
})

const eventStatuses = {
  snapshot: status, progress: literal('QUEUED', 'RUNNING', 'SAVING', 'RECONCILING'),
  choice_required: literal('WAITING_CHOICE', 'WAITING_FINAL'), decision_accepted: literal('QUEUED'),
  complete: literal('COMPLETED'), failed: literal('FAILED'), cancelled: literal('CANCELLED'),
  expired: literal('EXPIRED')
}
const errorCodes = {
  unauthorized: 401, not_allowed: 403, not_found: 404, request_conflict: 409, stale_draft: 409,
  stale_interaction: 409, invalid_option: 409, saving: 409, active_task: 409, expired: 410,
  invalid_request: 422, unavailable: 503
} as const
const keyOf = <T extends object>(map: T) => (value: unknown): value is keyof T =>
  typeof value === 'string' && Object.prototype.hasOwnProperty.call(map, value)
const success = <T>(data: Guard<T>) => object({
  code: literal(0), message: nullable((v: unknown): v is string => typeof v === 'string'), data
})
const summary = object({ taskId: uuid, destination: text, updatedAt: instant, status, expiresAt: nullable(instant) })

export const interactiveContract = {
  CreatePlan: create,
  Decision: decision,
  CapabilitiesResult: success(object({
    canCreate: bool, canResume: bool, currency, scope, maxBudgetCents: limit,
    maxRevisions: literal(2), savePolicy: literal('AUTO_IF_COMPLETE_WITHIN_LIMIT_EXCEPT_REFRESH')
  })),
  CreatedResult: success(object({ ...task, workflowVersion, status: literal('QUEUED') })),
  AcceptedResult: success(object({ ...task, operationId: uuid, baseDraftVersion: version, status: literal('QUEUED') })),
  CancelledResult: success(object({ ...task, status: literal('CANCELLED') })),
  ListResult: success(object({ items: array(summary), nextCursor: nullable(text) })),
  SnapshotResult: success(snapshot),
  PlanEvent: refine(object({ event: keyOf(eventStatuses), data: snapshot }),
    frame => eventStatuses[frame.event](frame.data.status)),
  PlanError: refine(object({
    code: literal(401, 403, 404, 409, 410, 422, 503), message: text,
    data: object({ reason: keyOf(errorCodes), status: nullable(status) })
  }), e => errorCodes[e.data.reason] === e.code && (e.code === 409 || e.data.status === null))
}

export type InteractiveContract = {
  [K in keyof typeof interactiveContract]: Value<typeof interactiveContract[K]>
}
export type CreatePlan = InteractiveContract['CreatePlan']
export type Decision = InteractiveContract['Decision']
export type PlanSnapshot = InteractiveContract['SnapshotResult']['data']
export type PlanEvent = InteractiveContract['PlanEvent']
export type PlanError = InteractiveContract['PlanError']
