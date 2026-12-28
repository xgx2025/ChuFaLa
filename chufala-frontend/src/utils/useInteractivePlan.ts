import { computed, onActivated, onDeactivated, onMounted, onBeforeUnmount, reactive, ref, shallowRef } from 'vue'
import { interactivePlans as api } from '@/api/agent'
import { interactiveContract as contract, isPlanKey, type CreatePlan, type Decision, type PlanSnapshot } from '@/api/interactivePlan'
import { useTokenStore } from '@/stores/token'
import { useUserInfoStore } from '@/stores/userInfo'
import { authSse, SseHttpError } from './authSse'
import { active, nextFrame, pending } from './interactiveProgress'
import router from '@/router'

type Item = Awaited<ReturnType<typeof api.list>>['items'][number]
type Creation = { body: CreatePlan, revision: string }
type Bookmark = { taskId: string, eventSeq?: string, requests?: string[], cancelKey?: string }
type Failure = { response?: { status: number, data?: unknown } }

export function useInteractivePlan(blocked: () => boolean, saved: (id: string) => void) {
  const tokens = useTokenStore()
  const user = useUserInfoStore()
  const owner = String(user.info.id || '')
  const session = tokens.session
  const key = 'chufala:budget:' + owner
  const capability = shallowRef<Awaited<ReturnType<typeof api.capabilities>>>()
  const list = ref<Item[]>([])
  const listing = ref(false)
  const listError = ref(false)
  const cursor = ref<string | null>()
  const drawer = ref(false)
  const panel = ref(false)
  const view = shallowRef<PlanSnapshot>()
  const destination = ref('')
  const busy = ref(false)
  const message = ref('')
  const selected = ref('')
  const failed = ref(false)
  const creating = shallowRef<Creation>()
  const task = ref('')
  const todo = computed(() => list.value.find(i => pending(i.status)))
  let requests: string[] | undefined
  let cancelKey = ''
  let visible = false
  let generation = 0
  let subscription = 0
  let listVersion = 0
  let checkVersion = 0
  let retries = 0
  let acceptedSeq = 0n
  let timer: number | undefined
  let stream: ReturnType<typeof authSse> | undefined

  function current(version: number) {
    return visible && generation === version && !!owner && String(user.info.id) === owner &&
      tokens.session === session && !!tokens.accessToken
  }
  function cache(value?: Bookmark | { createRequestId: string }) {
    try {
      if (value) sessionStorage.setItem(key, JSON.stringify(value))
      else sessionStorage.removeItem(key)
    } catch { /* 仍可从本人列表恢复 */ }
  }
  function checkpoint(card: PlanSnapshot) {
    cache({ taskId: card.taskId, eventSeq: card.eventSeq, requests, cancelKey: cancelKey || undefined })
  }
  function stop() {
    subscription++
    window.clearTimeout(timer)
    stream?.close()
    stream = undefined
  }
  function clear() {
    stop()
    generation++
    panel.value = busy.value = failed.value = false
    view.value = creating.value = requests = undefined
    selected.value = task.value = destination.value = message.value = cancelKey = ''
    retries = 0
    acceptedSeq = 0n
  }
  async function check() {
    const version = ++checkVersion
    try {
      const cap = await api.capabilities()
      if (version === checkVersion && current(generation)) capability.value = cap
    } catch {
      if (version === checkVersion) capability.value = undefined
    }
  }
  async function load(more = false) {
    const version = ++listVersion
    listing.value = true
    listError.value = false
    try {
      const page = await api.list(more && cursor.value ? { cursor: cursor.value } : undefined)
      if (version !== listVersion || !current(generation)) return
      list.value = more ? [...list.value, ...page.items.filter(i => !list.value.some(t => t.taskId === i.taskId))] : page.items
      cursor.value = page.nextCursor
    } catch (e) {
      if (version === listVersion) listError.value = (e as Failure).response?.status !== 404
    } finally {
      if (version === listVersion) listing.value = false
    }
  }
  function leave() {
    clear()
    cache()
    void load()
  }
  function apply(data: PlanSnapshot) {
    if (data.taskId !== task.value || BigInt(data.eventSeq) < acceptedSeq ||
        (view.value && BigInt(data.eventSeq) < BigInt(view.value.eventSeq)))
      throw new Error('无法核对进度')
    if (data.interactionId !== view.value?.interactionId) {
      requests = undefined
      selected.value = ''
    }
    if (!view.value) {
      // 同一任务、同一序号的选项顺序固定。仅复用请求号，必须由用户再次明确点击。
      try {
        const previous = JSON.parse(sessionStorage.getItem(key) || '{}')
        if (previous.taskId === data.taskId) {
          if (isPlanKey(previous.cancelKey)) cancelKey = previous.cancelKey
          if (previous.eventSeq === data.eventSeq && Array.isArray(previous.requests) &&
              previous.requests.length === data.options.length && previous.requests.every(isPlanKey))
            requests = previous.requests
        }
      } catch { /* 不读取本地业务数据 */ }
    }
    if (data.eventSeq !== view.value?.eventSeq) retries = 0
    view.value = data
    checkpoint(data)
    if (active(data.status)) return
    stop()
    void load()
    if (data.status === 'COMPLETED' && data.planId) {
      cache()
      clear()
      saved(data.planId)
    } else if (!pending(data.status)) cache()
  }
  function fail(text: string) {
    stop()
    failed.value = true
    message.value = text
  }
  function connect() {
    stop()
    const version = generation
    const connection = subscription
    const valid = () => current(version) && subscription === connection
    const watchdog = () => {
      window.clearTimeout(timer)
      timer = window.setTimeout(() => {
        if (valid()) recover(true)
      }, 15000)
    }
    function recover(snapshot = false) {
      if (!valid()) return
      stop()
      if (++retries > 5) return fail('连接已暂停，规划仍会保留。请检查网络后刷新。')
      message.value = '正在重新连接…'
      timer = window.setTimeout(() => {
        if (!current(version)) return
        if (snapshot || retries >= 3) void refresh()
        else connect()
      }, snapshot ? 0 : Math.min(8000, 500 * 2 ** (retries - 1)))
    }
    watchdog()
    stream = authSse(api.events(task.value), {
      lastEventId: view.value?.eventSeq,
      stopWhen: () => false,
      onMessage(text, event, id) {
        if (!valid() || !view.value) return
        try {
          const next = nextFrame(view.value, text, event, id)
          if (!next) return
          // 补发批次中间的等待可能早已被其他设备处理。先核对当前交互再开放按钮。
          if (next.interactionId) return void refresh()
          message.value = ''
          apply(next)
          if (valid()) watchdog()
        } catch { recover(true) }
      },
      onClose: () => recover(),
      onError(error) {
        if (!valid()) return
        if (error instanceof SseHttpError && error.status === 401) {
          clear()
          tokens.removeToken()
          void router.push('/login')
        } else recover(error instanceof SseHttpError)
      }
    })
  }
  async function refresh(note = '') {
    if (!task.value || busy.value || !current(generation)) return
    stop()
    const version = generation
    busy.value = true
    failed.value = false
    message.value = note
    try {
      const data = await api.snapshot(task.value)
      if (!current(version)) return
      apply(data)
      if (active(data.status)) connect()
    } catch (e) {
      if (!current(version)) return
      if ((e as Failure).response?.status === 404) {
        cache()
        view.value = undefined
        fail('找不到这次规划，请返回查看本人任务。')
      } else fail('暂时无法核对最新进度，请恢复网络后刷新。')
    } finally {
      if (current(version)) busy.value = false
    }
  }
  function open(id: string, name = '', restoring = false) {
    if (blocked() || !current(generation) || busy.value) return
    clear()
    drawer.value = false
    panel.value = true
    task.value = id
    destination.value = name
    if (!restoring) cache({ taskId: id })
    void refresh()
  }

  // 只有本次页面内保留表单副本。重开页面凭创建号查本人任务，不自动再次创建。
  async function locate(id: string, version: number) {
    const page = await api.list({ createRequestId: id })
    if (!current(version)) return true
    const item = page.items[0]
    if (!item) return false
    busy.value = false
    open(item.taskId, item.destination)
    return true
  }
  async function submit(retry = false) {
    const input = creating.value
    if (!input || busy.value || !current(generation)) return
    const version = generation
    busy.value = true
    failed.value = false
    message.value = '正在提交预算规划…'
    const id = input.body.requestId
    cache({ createRequestId: id })
    try {
      if (retry && await locate(id, version)) return
      const receipt = await api.create(input.body, input.revision)
      if (!current(version)) return
      busy.value = false
      open(receipt.taskId, input.body.plan.destination)
    } catch (e) {
      if (!current(version)) return
      const response = (e as Failure).response
      const reason = contract.PlanError(response?.data) ? response.data.data.reason : ''
      if ([403, 404, 409, 422].includes(response?.status ?? 0)) {
        cache()
        creating.value = undefined
        fail(reason === 'active_task' ? '已有规划在处理，请先查看当前任务。' :
          reason === 'request_conflict' ? '需求或长期偏好已变更，请返回重新核对。' :
          response?.status === 422 ? '请返回检查出发日期和预算。' : '暂不开放新建，请返回选择普通规划。')
        void check()
        void load()
      } else {
        try { if (await locate(id, version)) return } catch { /* 保留相同请求号 */ }
        if (current(version)) fail('未收到创建结果。重试将先查找原请求。')
      }
    } finally {
      if (current(version)) busy.value = false
    }
  }
  function create(plan: unknown, revision: string) {
    if (blocked() || panel.value || !current(generation) || !capability.value?.canCreate) return false
    const body = { requestId: crypto.randomUUID(), plan: JSON.parse(JSON.stringify(plan)), budgetConfirmed: true }
    if (!contract.CreatePlan(body)) return false
    clear()
    panel.value = true
    destination.value = body.plan.destination
    creating.value = { body, revision }
    void submit()
    return true
  }

  async function act(option?: string) {
    const card = view.value
    if (!card || busy.value || failed.value || !current(generation)) return
    let decision: Decision | undefined
    if (option !== undefined) {
      const index = card.options.findIndex(o => o.optionId === option)
      if (!capability.value?.canResume || !card.interactionId || index < 0) return
      if (!card.expiresAt || Date.parse(card.expiresAt) <= Date.now()) return refresh()
      requests ??= card.options.map(() => crypto.randomUUID())
      decision = { requestId: requests[index]!, interactionId: card.interactionId,
        baseDraftVersion: card.draftVersion, optionId: option, confirmed: true }
      selected.value = option
    } else {
      if (!card.actions.includes('cancel')) return
      cancelKey ||= crypto.randomUUID()
    }
    checkpoint(card)
    const version = generation
    stop()
    busy.value = true
    message.value = option ? '正在提交选择…' : '正在取消…'
    let note = option ? '选择已受理，正在复核费用。' : ''
    try {
      const result = decision ? await api.decide(card.taskId, decision) : await api.cancel(card.taskId, cancelKey)
      if (result.taskId !== card.taskId || ('baseDraftVersion' in result && result.baseDraftVersion !== card.draftVersion))
        throw new Error()
      if (!current(version)) return
      // 受理回执只设下限，不能用旧快照恢复已消费的按钮，也不能据此宣布完成。
      acceptedSeq = BigInt(result.eventSeq)
      if (acceptedSeq > BigInt(card.eventSeq)) view.value = undefined
    } catch (e) {
      if (!current(version)) return
      const status = (e as Failure).response?.status
      note = status === 409 || status === 410 ? '原操作已失效，已重新查询。' : '未确认操作结果，请核对当前状态后再试。'
      void check()
    }
    if (!current(version)) return
    busy.value = false
    await refresh(note)
  }

  async function resume() {
    if (visible || !owner || !tokens.accessToken) return
    visible = true
    const version = generation
    void check()
    void load()
    if (blocked()) return
    try {
      const stored = JSON.parse(sessionStorage.getItem(key) || '{}')
      if (isPlanKey(stored.taskId)) open(stored.taskId, '', true)
      else if (isPlanKey(stored.createRequestId) && !await locate(stored.createRequestId, version)) cache()
    } catch { /* 本人任务列表仍可重试 */ }
  }
  function pause() {
    visible = false
    clear()
    listVersion++
    checkVersion++
    drawer.value = false
    list.value = []
    capability.value = undefined
  }
  function sync() {
    if (!current(generation) || document.hidden || busy.value) return
    void check()
    if (task.value) void refresh()
    else void load()
  }
  onMounted(() => {
    void resume()
    window.addEventListener('online', sync)
    window.addEventListener('focus', sync)
    document.addEventListener('visibilitychange', sync)
  })
  onActivated(resume)
  onDeactivated(pause)
  onBeforeUnmount(() => {
    pause()
    window.removeEventListener('online', sync)
    window.removeEventListener('focus', sync)
    document.removeEventListener('visibilitychange', sync)
  })
  return reactive({ capability, list, listing, listError, cursor, drawer, panel, view, destination, busy, message,
    selected, failed, creating, task, todo, load, open, leave, create, act, sync, retry: () => submit(true) })
}
