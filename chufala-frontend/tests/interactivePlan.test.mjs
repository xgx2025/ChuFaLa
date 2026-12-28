import assert from 'node:assert/strict'
import { readFileSync } from 'node:fs'
import { after, test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { createPinia, setActivePinia } from 'pinia'
import { createServer } from 'vite'

const json = path => JSON.parse(readFileSync(new URL('../../' + path, import.meta.url), 'utf8'))
const fixture = name => json('chufala-backend/chufala-web/src/test/resources/budget/contract/' + name + '.json')
const samples = fixture('public')
const openapi = json('chufala-ai/openapi-interactive.json')
const vite = await createServer({
  configFile: false,
  resolve: { alias: { '@': fileURLToPath(new URL('../src', import.meta.url)) } },
  optimizeDeps: { noDiscovery: true },
  server: { middlewareMode: true, hmr: false, watch: null },
  appType: 'custom',
  plugins: [{
    name: 'offline-ui',
    enforce: 'pre',
    load(id) {
      if (/\/src\/router\/index\.[jt]s$/.test(id)) return 'export default { push() {} }'
    }
  }]
})
after(() => vite.close())
setActivePinia(createPinia())
const { interactiveContract } = await vite.ssrLoadModule('/src/api/interactivePlan.ts')
const { readSse } = await vite.ssrLoadModule('/src/utils/sse.ts')
const { nextFrame } = await vite.ssrLoadModule('/src/utils/interactiveProgress.ts')

test('大序号下只推进同一任务的连续帧，快照可跨缺口，半帧不提交', async () => {
  const waiting = samples.waiting.body.data
  const current = { ...waiting, eventSeq: '9007199254740992' }
  const frame = (data, event = 'choice_required', id = data.eventSeq) =>
    nextFrame(current, JSON.stringify(data), event, id)
  assert.deepEqual(frame(waiting), waiting)
  assert.equal(frame(current), undefined)
  assert.equal(frame({ ...current, eventSeq: '1' }, 'snapshot'), undefined)
  const gap = { ...waiting, eventSeq: '9007199254740995' }
  assert.throws(() => frame(gap))
  assert.deepEqual(frame(gap, 'snapshot'), gap)
  assert.throws(() => frame(waiting, 'complete'))
  assert.throws(() => frame(waiting, 'snapshot', '9'))
  assert.throws(() => frame({ ...waiting, taskId: samples.create.body.requestId }))
  const bytes = new TextEncoder().encode('id:' + waiting.eventSeq + '\r\nevent:choice_required\r\ndata:' +
    JSON.stringify(waiting) + '\r\n\r\nid:9007199254740994\nevent:complete\ndata:{"taskId":')
  const seen = []
  await readSse(new ReadableStream({ start(c) {
    for (const b of bytes) c.enqueue(Uint8Array.of(b))
    c.close()
  } }), (data, event, id) => { seen.push(nextFrame(current, data, event, id)) })
  assert.deepEqual(seen, [waiting])
})

test('能力、本人分页、创建、取消复用鉴权并拒收伪造字段', async () => {
  const { useTokenStore } = await vite.ssrLoadModule('/src/stores/token.ts')
  const { default: request } = await vite.ssrLoadModule('/src/utils/request.ts')
  const { interactivePlans: api } = await vite.ssrLoadModule('/src/api/agent.ts')
  useTokenStore().setToken('local', 'mock')
  const calls = []
  const responses = ['capabilities', 'list', 'created', 'cancelled']
  request.defaults.adapter = async config => {
    calls.push(config)
    const data = samples[responses.shift()]?.body ?? { ...samples.waiting.body, owner: 'other' }
    return { data, config, status: 200, headers: {} }
  }
  assert.equal((await api.capabilities()).canCreate, false)
  await api.list({ cursor: 'previous' })
  const body = samples.create.body
  const created = await api.create(body, 'pref-1')
  await api.cancel(created.taskId, body.requestId)
  await assert.rejects(api.snapshot(created.taskId))
  assert.equal(calls[1].params.cursor, 'previous')
  assert.equal(calls[2].headers['X-Preference-Revision'], 'pref-1')
  assert.deepEqual(JSON.parse(calls[2].data), body)
  assert.equal(calls[3].headers['Idempotency-Key'], body.requestId)
  assert.equal(calls[3].method, 'delete')
  assert.ok(calls.every(c => c.headers.Authorization === 'Bearer local'))
})

test('切账号后迟到的续期不覆盖新令牌，也不在新账号重试旧决定', async () => {
  const { useTokenStore } = await vite.ssrLoadModule('/src/stores/token.ts')
  const { default: request } = await vite.ssrLoadModule('/src/utils/request.ts')
  const { interactivePlans: api } = await vite.ssrLoadModule('/src/api/agent.ts')
  const store = useTokenStore()
  store.setToken('alice', 'refresh-a')
  let count = 0
  request.defaults.adapter = async config => {
    count++
    if (config.url === '/auth/refreshToken') {
      store.setToken('bob', 'refresh-b')
      return { config, status: 200, data: { code: 0, data: { accessToken: 'late', refreshToken: 'late' } } }
    }
    throw { config, response: { status: 401 } }
  }
  const send = () => api.decide(samples.waiting.body.data.taskId, samples.decide.body)
  const results = await Promise.allSettled([send(), send()])
  assert.ok(results.every(r => r.status === 'rejected'))
  assert.equal(store.accessToken, 'bob')
  assert.equal(count, 3)
})

test('每个浏览器消息都有合法样例与独立的 OpenAPI 定义', () => {
  assert.deepEqual(new Set(Object.keys(interactiveContract)), new Set(Object.values(samples).map(s => s.model)))
  for (const [name, { model, body }] of Object.entries(samples)) {
    assert.ok(interactiveContract[model](body), name)
    assert.equal(openapi.components.schemas[model].additionalProperties, false)
    assert.equal(interactiveContract[model]({ ...body, owner: 'other' }), false, name)
  }
  assert.ok(Object.keys(openapi.paths).every(path => path.startsWith('/agent/interactive-plans')))
  assert.doesNotMatch(JSON.stringify(openapi), /checkpointId|threadId|interruptId|graphGeneration|userId/)
})

test('拒绝所有公开契约反例与内部载荷', () => {
  for (const item of fixture('invalid')) {
    if (!samples[item.sample]) continue
    const { model, body } = structuredClone(samples[item.sample])
    const parts = item.path.split('.')
    const key = parts.pop()
    const parent = parts.reduce((obj, k) => obj[k], body)
    if ('value' in item) parent[key] = item.value
    else delete parent[key]
    assert.equal(interactiveContract[model](body), false, item.sample + '.' + item.path)
  }
  for (const { body } of Object.values(fixture('internal'))) {
    for (const guard of Object.values(interactiveContract)) assert.equal(guard(body), false)
  }
  for (const { sample, expected } of fixture('conflicts')) {
    if (sample === 'decide') assert.ok(interactiveContract.PlanError(expected))
  }
})

test('变价达标仍需按新草稿确认，旧卡冲突不等于已保存', () => {
  const card = samples.priceCard.body.data
  const decision = samples.confirmPrice.body
  assert.equal(card.status, 'WAITING_FINAL')
  assert.equal(card.reason, 'price_changed')
  assert.equal(card.refresh.previousTotalCents, samples.waiting.body.data.estimate.totalCents)
  assert.equal(card.estimate.totalCents, 99000)
  assert.equal(card.options.length, 1)
  assert.equal(card.options[0].change, null)
  assert.equal(decision.baseDraftVersion, card.draftVersion)
  assert.equal(decision.optionId, card.options[0].optionId)
  assert.equal(decision.interactionId, card.interactionId)
  assert.notEqual(decision.interactionId, samples.decide.body.interactionId)
  assert.equal(samples.oldPriceCard.body.data.reason, 'stale_draft')
  assert.ok(interactiveContract.PlanEvent({ event: 'choice_required', data: card }))
  assert.equal(interactiveContract.PlanEvent({ event: 'complete', data: card }), false)
})

test('SSE 的十进制游标不经浮点转换，等待帧按快照解码', async () => {
  const { event, data } = samples.event.body
  const raw = 'id:' + data.eventSeq + '\nevent:' + event + '\ndata:' + JSON.stringify(data) + '\n\n'
  const seen = []
  await readSse(new Response(raw).body, (text, event, id) => {
    const snapshot = JSON.parse(text)
    assert.ok(interactiveContract.PlanEvent({ event, data: snapshot }))
    assert.equal(id, snapshot.eventSeq)
    seen.push(id)
  })
  assert.deepEqual(seen, ['9007199254740993'])
})

test('原表单仍提交 /agent/plan 并返回字符串任务号，刷新重试保留选择与请求号', async t => {
  const { ElMessage } = await import('element-plus')
  const toast = t.mock.method(ElMessage, 'error', () => {})
  const { useTokenStore } = await vite.ssrLoadModule('/src/stores/token.ts')
  const { default: request } = await vite.ssrLoadModule('/src/utils/request.ts')
  const { getTripPlanService } = await vite.ssrLoadModule('/src/api/agent.ts')
  useTokenStore().setToken('before', 'synthetic')
  const calls = []
  const error = samples.saving.body
  request.defaults.adapter = async config => {
    const response = (data, status = 200) => ({ config, data, status, headers: {} })
    calls.push({ url: config.url, body: JSON.parse(config.data), headers: config.headers.toJSON() })
    if (config.url === '/agent/plan') return response({ code: 0, data: 'old-task' })
    if (config.url === '/auth/refreshToken') {
      return response({ code: 0, data: { accessToken: 'after', refreshToken: 'next' } })
    }
    if (calls.length === 2) throw { config, response: response(null, 401) }
    if (calls.length === 4) return response(samples.accepted.body, 202)
    if (calls.length === 5) throw { config, response: response(error, 409) }
    return response(error)
  }
  const plan = samples.create.body.plan
  assert.equal((await getTripPlanService(plan, 'rev-1')).data, 'old-task')
  assert.equal(calls[0].headers['X-Preference-Revision'], 'rev-1')
  assert.deepEqual(calls[0].body, plan)
  const path = '/agent/interactive-plans/' + samples.waiting.body.data.taskId + '/decisions'
  const send = () => request.post(path, samples.decide.body)
  assert.ok(interactiveContract.AcceptedResult(await send()))
  assert.deepEqual(calls.map(c => c.url), ['/agent/plan', path, '/auth/refreshToken', path])
  assert.deepEqual(calls[1].body, calls[3].body)
  assert.equal(calls[3].headers.Authorization, 'Bearer after')
  await assert.rejects(send, err => err.response.status === 409 && interactiveContract.PlanError(err.response.data))
  await assert.rejects(send, err => interactiveContract.PlanError(err))
  assert.equal(toast.mock.calls[0].arguments[0], error.message)
  assert.equal(calls.length, 6)
})
