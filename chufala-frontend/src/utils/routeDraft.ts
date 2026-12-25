import { computed, ref, shallowRef } from 'vue'

type Place = { id: string, name: string, image?: string }
type Activity = Place & { visit?: { minutes: number } }
type Stop = Place & { minutes: number | '' }
type Snapshot = { days: Stop[][], index: number }

const simplify = ({ id, name, image, visit }: Activity): Stop =>
  ({ id, name, image, minutes: visit?.minutes ?? 60 })

export function validMinutes(value: Stop['minutes']) {
  return typeof value === 'number' && Number.isInteger(value) && value >= 1 && value <= 720
}

export function stayTime(stops: Stop[]) {
  if (!stops.every(s => validMinutes(s.minutes))) return '时长待调整'
  const total = stops.reduce((sum, s) => sum + Number(s.minutes), 0)
  return [total >= 60 && Math.floor(total / 60) + ' 小时', total % 60 && total % 60 + ' 分钟']
    .filter(Boolean).join(' ') || '0 分钟'
}

// 只替换改动过的日程和景点，历史快照可共享其余内容。一次拖放只记一次撤销。
export function useRouteDraft(schedules: { activities: Activity[] }[], selected: number, lockedIds: string[]) {
  const initial = schedules.map(day => day.activities.map(simplify))
  const active = ref(selected)
  const days = shallowRef(initial)
  const today = computed(() => days.value[active.value]!)
  const dirty = computed(() => days.value.map((day, index) => {
    const base = initial[index]!
    return day.length !== base.length || day.some((s, i) => s.id !== base[i]?.id || s.minutes !== base[i]?.minutes)
  }))
  const changed = computed(() => dirty.value.some(Boolean))
  const locked = (s: Stop) => lockedIds.includes(s.id)
  const past = shallowRef<Snapshot[]>([])
  const future = shallowRef<Snapshot[]>([])
  const snapshot = () => ({ days: days.value, index: active.value })
  let typing: string | undefined
  function commit(next: Stop[][], inputId?: string) {
    if (!inputId || typing !== inputId) past.value = [...past.value.slice(-49), snapshot()]
    typing = inputId
    future.value = []
    days.value = next
  }
  function restore(from: typeof past, to: typeof past) {
    const previous = from.value[from.value.length - 1]
    if (!previous) return
    typing = undefined
    to.value = [...to.value, snapshot()]
    from.value = from.value.slice(0, -1)
    days.value = previous.days
    active.value = previous.index
  }
  function replaceDay(day: Stop[], inputId?: string) {
    const next = days.value.slice()
    next[active.value] = day
    commit(next, inputId)
  }
  function resize(index: number, minutes: Stop['minutes'], input = false) {
    const stop = today.value[index]
    if (!stop || locked(stop) || stop.minutes === minutes) return
    const day = today.value.slice()
    day[index] = { ...stop, minutes }
    replaceDay(day, input ? stop.id : undefined)
  }
  function move(index: number, target: number, position?: number) {
    const stop = today.value[index]
    const dest = days.value[target]
    if (!stop || locked(stop) || !dest) return
    const sameDay = target === active.value
    if (!sameDay && dest.length >= 6) return
    const at = position ?? dest.length
    if (sameDay && (at === index || at < 0 || at >= dest.length)) return
    const next = days.value.slice()
    const source = today.value.slice()
    source.splice(index, 1)
    const arrival = sameDay ? source : dest.slice()
    arrival.splice(at, 0, stop)
    next[active.value] = source
    next[target] = arrival
    commit(next)
  }
  function changeStop(index: number, stop?: Stop) {
    const day = today.value.slice()
    if (day[index] && locked(day[index])) return
    if (index === day.length && (!stop || day.length >= 6)) return
    if (stop) day.splice(index, 1, stop)
    else day.splice(index, 1)
    replaceDay(day)
  }
  function importDay(activities: Activity[]) {
    if (today.value.some(locked)) return '当天有锁定项，不能整天替换'
    if (!activities?.length || activities.length > 6) return '每天需安排 1 至 6 个景点'
    const used = new Set(days.value.filter((_, i) => i !== active.value).flat().map(s => s.id))
    for (const place of activities) {
      if (used.has(place.id)) return place.name + ' 已在行程中，请选择其他安排'
      used.add(place.id)
    }
    replaceDay(activities.map(simplify))
  }
  return {
    active, days, today, dirty, changed, locked, resize, move, changeStop, importDay,
    endInput: () => { typing = undefined },
    canUndo: computed(() => past.value.length > 0),
    canRedo: computed(() => future.value.length > 0),
    undo: () => restore(past, future),
    redo: () => restore(future, past),
    reset: () => commit(initial),
  }
}
