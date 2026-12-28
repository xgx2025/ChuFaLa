import { after, test } from 'node:test'
import assert from 'node:assert/strict'
import { readdirSync, readFileSync } from 'node:fs'
import { fileURLToPath } from 'node:url'
import { createServer } from 'vite'
import { createPinia, setActivePinia } from 'pinia'

const fixture = name => readFileSync(new URL('../../chufala-backend/chufala-web/src/test/resources/m0/' + name, import.meta.url), 'utf8')
const vite = await createServer({
  configFile: false,
  resolve: { alias: { '@': fileURLToPath(new URL('../src', import.meta.url)) } },
  server: { middlewareMode: true, hmr: false, watch: null },
  appType: 'custom'
})
after(() => vite.close())
setActivePinia(createPinia())
const { readSse } = await vite.ssrLoadModule('/src/utils/sse.ts')
const { parseProposal, restoreDrafts, streamReply, followChatStream } = await vite.ssrLoadModule('/src/utils/chatStream.ts')
const { parseProgress, progressRows } = await vite.ssrLoadModule('/src/utils/chatProgress.ts')
const { completedPhotos, historyPhotos, parsePhotos } = await vite.ssrLoadModule('/src/utils/chatPhotos.ts')
const { renderChatMarkdown } = await vite.ssrLoadModule('/src/utils/chatMarkdown.ts')
const { lastTravelDate, validatePlan, budgetLabel, budgetComparison } = await vite.ssrLoadModule('/src/utils/plan.ts')
const { budgetUsage, costRows, money, percent } = await vite.ssrLoadModule('/src/utils/budget.ts')
const { useRouteDraft, validMinutes, stayTime } = await vite.ssrLoadModule('/src/utils/routeDraft.ts')
const { useTokenStore } = await vite.ssrLoadModule('/src/stores/token.ts')
useTokenStore().accessToken = 'offline'

test('终态丢失时仅核对原消息，按已保存的完整正文和卡片结束订阅', async () => {
  let closed = 0
  const stream = new ReadableStream({
    start(c) { c.enqueue(new TextEncoder().encode('id:1\nevent:delta\ndata:"开头"\n\n')) },
    cancel() { closed++ }
  })
  const reply = { content: '' }
  let queries = 0
  await streamReply('77', new Response(stream), reply, () => {}, new AbortController().signal,
    undefined, undefined, async () => ++queries === 1 ? { generationStatus: 'GENERATING' }
      : { generationStatus: 'COMPLETED', content: '开头和后文', drafts: [{ draftId: 'd' }] }, 10)
  assert.equal(closed, 1)
  assert.equal(queries, 2)
  assert.deepEqual(reply, { generationStatus: 'COMPLETED', content: '开头和后文', drafts: [{ draftId: 'd' }] })
})

test('按天气名称匹配本地图标，保留晴阴别名，缺少图片时只展示文字', async () => {
  const { weatherIcon } = await vite.ssrLoadModule('/src/utils/weather.ts')
  assert.equal(weatherIcon(' 薄雾 '), '/weather/薄雾.png')
  assert.equal(weatherIcon('晴'), '/weather/晴天.png')
  assert.equal(weatherIcon('阴'), '/weather/阴天.png')
  for (const file of readdirSync(new URL('../public/weather/', import.meta.url))) {
    if (file.endsWith('.png')) assert.equal(weatherIcon(file.slice(0, -4)), '/weather/' + file)
  }
  assert.equal(weatherIcon('暂无预报'), null)
  assert.equal(weatherIcon(), null)
})

test('一句话只预填明确的字段，模糊日期、超范围数字和人均金额需确认', async () => {
  const { parseBrief } = await vite.ssrLoadModule('/src/utils/tripBrief.ts')
  const draft = parseBrief('清明想和女朋友去杭州三天，预算五千，喜欢拍照和美食，不想早起')
  assert.equal(draft.destination, '杭州')
  assert.equal(draft.startDate, undefined)
  assert.equal(draft.days, 3)
  assert.equal(draft.budget, 5000)
  assert.equal(draft.people, undefined)
  assert.deepEqual(draft.preferences, ['美食探索'])
  assert.ok(draft.note)
  const exact = parseBrief('2030年4月1日去杭州十四天，两人，预算12000元')
  assert.equal(exact.startDate, '2030-04-01')
  assert.equal(exact.days, 14)
  assert.equal(exact.people, 2)
  assert.equal(exact.budget, 12000)
  const invalid = parseBrief('2030-02-30 去杭州15天，31人，人均预算1000元')
  for (const field of ['startDate','days','people','budget']) assert.equal(invalid[field], undefined)
  assert.equal(parseBrief('预算1,200元').budget, undefined)
})

function fragmented(raw) {
  const bytes = new TextEncoder().encode(raw.replace(/\r?\n/g, '\r\n'))
  return new Response(new ReadableStream({
    start(controller) {
      for (const byte of bytes) controller.enqueue(Uint8Array.of(byte))
      controller.close()
    }
  }))
}

const step = (kind, state = 'DONE') => ({ kind, state })
const snapshot = (...steps) => ({ conversationId: '31', messageId: '9007199254740993', steps })

const photo = { name: '天子山', url: 'https://chufala.oss-cn-shenzhen.aliyuncs.com/00000000-0000-4000-8000-000000000001.jpg' }
test('配图只接受平台 HTTPS 对象，去重并排除额外参数、用户上传和不匹配的历史', async () => {
  const { url } = photo
  for (const invalid of [url.replace('https:', 'http:'), url.replace('.com/', '.com.evil/'),
    url.replace('.com/', '.com:443/'), url.replace('.com/', '.com@evil/'), url.replace('.com/', '.com/../'),
    url + '?sign=test', url + '#x', url + '\n', url.replace('.jpg', '.svg'), 'file:///a.jpg',
    'javascript:alert(1)', '//127.0.0.1/a.jpg', 'data:image/svg+xml,test', null]) {
    assert.equal(parsePhotos([{ ...photo, url: invalid }]), undefined, String(invalid))
  }
  const eight = Array.from({ length: 8 }, (_, i) => ({ name: '景点' + i, url: url.replace('1.jpg', i + '.jpg') }))
  assert.deepEqual(parsePhotos(eight), eight)
  assert.equal(parsePhotos([...eight, photo]), undefined)
  assert.deepEqual(parsePhotos([{ ...photo, extra: 'private' }, photo, null]), [photo])
  const row = { id: '21', conversationId: '31', role: 'assistant', generationStatus: 'COMPLETED', photos: [photo] }
  assert.deepEqual(historyPhotos(row, '31'), [photo])
  assert.equal(historyPhotos(row, '32'), undefined)
  assert.equal(historyPhotos({ ...row, role: 'user' }, '31'), undefined)
  assert.equal(historyPhotos({ ...row, generationStatus: 'CANCELLED' }, '31'), undefined)
})

test('只在对应消息完成时接收配图，正文、异会话和中断事件均无效', async () => {
  const data = JSON.stringify({ ...snapshot(), photos: [photo] })
  const { messageId, conversationId } = snapshot()
  assert.equal(completedPhotos(data, conversationId, '123'), undefined)
  assert.equal(completedPhotos(data, '99', messageId), undefined)
  assert.equal(completedPhotos('{', conversationId, messageId), undefined)
  for (const event of ['complete', 'failed', 'cancelled']) {
    const reply = { content: '', conversationId }
    await streamReply(messageId, fragmented(frame(1, 'delta', data) + frame(2, event, data) + frame(3, 'complete', data)),
      reply, () => {}, new AbortController().signal)
    assert.equal(reply.content, data)
    assert.deepEqual(reply.photos, event === 'complete' ? [photo] : undefined)
  }
  const reply = { content: '', conversationId }
  await streamReply(messageId, fragmented(frame(1, 'delta', data) + frame(2, 'complete', '')),
    reply, () => {}, new AbortController().signal)
  assert.equal(reply.photos, undefined)
})

test('Markdown 不发起图片请求，隐藏图址表格，保留引用和普通链接', () => {
  for (const content of ['![风景](' + photo.url + ')', '[风景](' + photo.url + ')', photo.url,
    '![风景][pic]\n\n[pic]: ' + photo.url, '<img src="https://tracker.invalid/x" onerror="alert(1)">',
    '<iframe src="https://tracker.invalid/x"></iframe>', '![风景](data:image/png;base64,AAAA)',
    '[链接](javascript:alert%281%29)', '[链接](//tracker.invalid/x)', '[链接](https://user@tracker.invalid)']) {
    assert.doesNotMatch(renderChatMarkdown(content, false), /<(?:img|iframe|a\s)|aliyuncs/i)
  }
  const table = '| 景点 | 图片地址 |\n|---|---|\n| 天子山 | ' + photo.url + ' |\n'
  assert.match(renderChatMarkdown(table, false), /天子山/)
  assert.doesNotMatch(renderChatMarkdown('天子山\n（hasPhoto：有配图）\n\n袁家界 (hasPhoto: true)', false), /hasPhoto|有配图|true/)
  assert.doesNotMatch(renderChatMarkdown('天子山\n（hasPhoto：有配', true), /hasPhoto/)
  assert.doesNotMatch(renderChatMarkdown(table, false), /table|aliyuncs/)
  assert.doesNotMatch(renderChatMarkdown('景点图片：' + photo.url + '。', false), /aliyuncs/)
  assert.doesNotMatch(renderChatMarkdown('~~~\n' + photo.url + '\n~~~', false), /aliyuncs/)
  assert.match(renderChatMarkdown('| 景点 | 图片来源 |\n|---|---|\n| 天子山 | [出处](https://guide.example.org) |', false), /<a href=/)
  assert.doesNotMatch(renderChatMarkdown('看图 ' + photo.url.slice(0, -4), true), /aliyuncs/)
  assert.match(renderChatMarkdown('资料来源 [导览](https://guide.example.org/page)', false), /href="https:\/\/guide.example.org\/page" rel="noopener noreferrer nofollow"/)
  assert.match(renderChatMarkdown('| 城市 | 预算 |\n|---|---|\n| 杭州 | 100元 |', false), /<table>/)
})
const frame = (id, name, text) => `id:${id}\nevent:${name}\ndata:${JSON.stringify(text)}\n\n`

test('进度只接受本会话本消息的已知动作，去掉额外字段，忽略回退和未编号事件', async () => {
  const done = step('KNOWLEDGE')
  const valid = snapshot(done)
  const parse = (raw, previous) => parseProgress(raw, '31', valid.messageId, previous)
  for (const raw of [null, '{', snapshot(), snapshot(null), snapshot(step('constructor')), snapshot(step('internal')),
    snapshot(step('ROOMS', 'invalid')), snapshot(...Array(9).fill(done)), snapshot(step('WEATHER', 'RUNNING'), done),
    { ...valid, messageId: '9007199254740992' }, { ...valid, conversationId: '32' }]) assert.equal(parse(raw), undefined)
  assert.equal(parse(snapshot(step('KNOWLEDGE', 'RUNNING')), [done]), undefined)
  assert.equal(parse(snapshot(step('QUOTE')), [done]), undefined)
  assert.equal(parse(valid, [done, done]), undefined)
  assert.deepEqual(parse(snapshot({ ...done, arguments: 'secret' })), [done])
  const reply = { conversationId: '31', content: '' }
  await streamReply(valid.messageId, fragmented('event:progress\ndata:' + JSON.stringify(valid) + '\n\n' +
    frame(999, 'progress', { ...valid, conversationId: '32' }) + frame(2, 'delta', JSON.stringify(valid)) +
    frame(3, 'complete', '')), reply, () => {}, new AbortController().signal)
  assert.equal(reply.progress, undefined)
  assert.equal(reply.content, JSON.stringify(valid))
})

test('进度续传按快照覆盖，重复及逆序不重复计数，失败与停止保留未完成状态', async t => {
  const searching = step('ATTRACTIONS', 'RUNNING')
  const found = step('ATTRACTIONS')
  const weather = step('WEATHER', 'RUNNING')
  const event = (id, ...steps) => frame(id, 'progress', JSON.stringify(snapshot(...steps)))
  const reply = { conversationId: '31', content: '' }
  const first = event(1, searching) + event(2, found) + frame(3, 'delta', '甲') + event(4, found, searching)
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    assert.equal(options.headers['Last-Event-ID'], '4')
    assert.deepEqual(reply.progress, [found, searching])
    return fragmented(first + event(5, found, found) + event(6, found, found, weather) +
      event(7, searching) + frame(8, 'cancelled', '') + frame(9, 'complete', ''))
  })
  await streamReply(snapshot().messageId, fragmented(first), reply, () => {}, new AbortController().signal)
  assert.equal(reply.content, '甲')
  assert.equal(reply.generationStatus, 'CANCELLED')
  assert.deepEqual(progressRows(reply.progress).map(r => r.label), ['已查询景点 2 次', '查询天气'])
  const history = { conversationId: '31', progress: [found, found, weather] }
  await streamReply(snapshot().messageId, fragmented(event(1, searching) + frame(2, 'failed', 'internal')),
    history, () => {}, new AbortController().signal)
  assert.deepEqual(history.progress, [found, found, weather])
  assert.equal(history.generationStatus, 'FAILED')
  assert.doesNotMatch(history.notice, /internal/)
})

test('逐字节读取规划快照和 Java 完成结果，保留雪花 ID 及日期', async () => {
  const events = []
  await readSse(fragmented(fixture('plan.sse')).body, (data, event, id) => {
    events.push({ data: JSON.parse(data), event, id })
  })
  assert.deepEqual(events.map(e => [e.id, e.event]), [['11', 'snapshot'], ['12', 'complete']])
  const result = events[1].data
  const expected = JSON.parse(fixture('expected.json'))
  assert.equal(result.planId, '9007199254740993')
  assert.deepEqual(result.dailySchedules.map(d => d.weatherDate), expected.dates)
  assert.deepEqual(result.dailySchedules.map(d => d.weather), expected.weather)
  assert.equal(result.budgetSummary.total, expected.total)
  assert.equal(budgetComparison(result.budgetSummary, result.budget), '费用尚未算全')
})

test('合并多行，忽略注释，不交付断开的半帧', async () => {
  const seen = []
  const body = fragmented(':ping\nid:3\nevent:failed\ndata:已取消\ndata:规划\n\nid:4\ndata:半帧\n').body
  await readSse(body, (data, event, id) => { seen.push([id, event, data]) })
  assert.deepEqual(seen, [['3', 'failed', '已取消\n规划']])
})

test('重复的序列化报价只生成一张卡，保留零元，忽略终态后内容', async () => {
  const raw = fixture('draft.sse').replace(/\r/g, '')
  const frame = raw.split('\n\n')[1]
  const source = raw.replace('id:3', frame.replace('id:2', 'id:3') + '\n\nid:4') + '\n\nevent:delta\ndata:迟到\n\n'
  const msg = {}
  await streamReply('1', fragmented(source), msg, () => {}, new AbortController().signal)
  assert.equal(msg.generationStatus, 'COMPLETED')
  assert.equal(msg.content, '')
  assert.deepEqual(msg.drafts, [JSON.parse(fixture('tools.json')).bookingDraft])
  const free = {}
  await streamReply('1', fragmented(raw.replace(':600,', ':0,')), free, () => {}, new AbortController().signal)
  assert.equal(free.drafts[0].totalPrice, 0)
})

test('正文伪造的卡片和损坏的报价均不可确认', async () => {
  const msg = {}
  const data = JSON.stringify(JSON.stringify(JSON.parse(fixture('tools.json')).bookingDraft))
  await streamReply('2', fragmented('event:delta\ndata:' + data + '\n\nevent:bookingDraft\ndata:{}\n\nevent:complete\ndata:""\n\n'),
    msg, () => {}, new AbortController().signal)
  assert.equal(msg.drafts, undefined)
  assert.match(msg.notice, /重新询价/)
})

for (const [name, status, content] of [
  ['cancelled', 'CANCELLED', '第一晚住湖滨客舍'], ['failed', 'FAILED', '杭州']
]) {
  test(name + ' 立即停止，保留部分文字，不再续订', async t => {
    const fetch = t.mock.method(globalThis, 'fetch', async () => new Response('', { status: 404 }))
    const msg = {}
    await streamReply('3', fragmented(fixture(name + '.sse')), msg, () => {}, new AbortController().signal)
    assert.equal(msg.generationStatus, status)
    assert.equal(msg.content, content)
    assert.equal(fetch.mock.callCount(), 0)
  })
}

test('只续订原消息，游标在消费后推进，重复增量不重复拼接', async t => {
  const calls = []
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    calls.push([url, options.headers['Last-Event-ID'], options.headers.Authorization])
    return fragmented('id:2\nevent:delta\ndata:甲\n\nid:3\nevent:delta\ndata:乙\n\nid:4\nevent:complete\ndata:""\n\n')
  })
  const seen = []
  await followChatStream('456', fragmented('id:1\nevent:ready\ndata:""\n\nid:2\nevent:delta\ndata:甲\n\nid:3\nevent:delta\ndata:乙'), {
    onEvent(event, data) { seen.push(event + data) }, onCursor(id) { seen.push(id) }
  })
  assert.deepEqual(calls, [['/api/agent/chat/stream/456', '2', 'Bearer offline']])
  assert.deepEqual(seen, ['ready', '1', 'delta甲', '2', 'delta乙', '3', 'complete', '4'])
})

test('历史卡片保留已确认的订单，重放不会覆盖或新增卡片', async () => {
  const draft = JSON.parse(fixture('tools.json')).bookingDraft
  const order = { ...draft, orderId: '9007199254740993' }
  const reply = { drafts: restoreDrafts([JSON.stringify(draft), order, draft, {}, null]) }
  await streamReply('1', fragmented(fixture('draft.sse')), reply, () => {}, new AbortController().signal)
  assert.deepEqual(reply.drafts, [order])
})

test('刷新时流已失效，保留数据库部分回复', async t => {
  const fetch = t.mock.method(globalThis, 'fetch', async () => new Response('', { status: 404 }))
  const reply = { content: '已存片段' }
  await assert.rejects(streamReply('1', null, reply, () => {}, new AbortController().signal), /404/)
  assert.equal(reply.content, '已存片段')
  assert.equal(fetch.mock.callCount(), 1)
})

test('刷新从已消费位置继续，历史快照超前时不重复拼接', async t => {
  const seen = []
  t.mock.method(globalThis, 'fetch', async (_, options) => {
    assert.equal(options.headers['Last-Event-ID'], '2')
    return fragmented('id:3\nevent:delta\ndata:乙\n\nid:4\nevent:complete\ndata:""\n\n')
  })
  const reply = { content: '甲乙' }
  await streamReply('1', null, reply, () => {}, new AbortController().signal,
    { cursor: '2', characters: 1 }, position => seen.push(position))
  assert.equal(reply.content, '甲乙')
  assert.deepEqual(seen, [{ cursor: '3', characters: 2 }, { cursor: '4', characters: 2 }])
})

test('提案只从独立事件读取，断线补发不覆盖历史中已确认的状态', async () => {
  const view = { total: 999, hotels: [], missing: [], stops: [{ name: '室内馆', start: '09:00', end: '10:00' }] }
  const card = { planId: '9007199254740993', proposalId: '00000000-0000-4000-8000-000000000017',
    status: 'PENDING', baseVersion: 1, diff: { day: 2, before: view, after: view } }
  const reply = { content: '' }
  const raw = JSON.stringify(JSON.stringify(card))
  const frame = (id, type) => 'id:' + id + '\nevent:' + type + '\ndata:' + raw + '\n\n'
  const end = 'id:4\nevent:complete\ndata:""\n\n'
  const consume = data => streamReply('17', fragmented(data + end), reply, () => {}, new AbortController().signal)
  await consume(frame(1, 'delta'))
  assert.equal(reply.proposal, undefined)
  await consume(frame(2, 'tripProposal') + frame(3, 'tripProposal'))
  assert.deepEqual(reply.proposal, card)
  for (const day of [1, 3, 14]) assert.equal(parseProposal({ ...card, diff: { ...card.diff, day } })?.diff.day, day)
  for (const day of [0, 15, 2.1, '2']) assert.equal(parseProposal({ ...card, diff: { ...card.diff, day } }), undefined)
  reply.proposal.status = 'APPLIED'
  await consume(frame(2, 'tripProposal'))
  assert.equal(reply.proposal.status, 'APPLIED')
  for (const patch of [{ planId: 3 }, { baseVersion: '1' }, { diff: {} }, { status: 'wrong' }])
    assert.equal(parseProposal({ ...card, ...patch }), undefined)
})

test('无权限或过期时停止重试', async () => {
  for (const status of [401, 403, 404, 410, 429, 503]) {
    await assert.rejects(followChatStream('5', new Response('', { status }), { onEvent() {} }), new RegExp(String(status)))
  }
})

function routeDay(...ids) {
  return { activities: ids.map(id => ({ id, name: id, visit: { minutes: 60 } })) }
}

test('从手册所选日期开始编辑，拖动排序、跨天移动和还原均可按步撤销', () => {
  const plan = [routeDay('A'), routeDay('B', 'C', 'D')]
  const draft = useRouteDraft(plan, 1, [])
  const order = () => draft.days.value.map(day => day.map(s => s.id).join(''))
  assert.equal(draft.active.value, 1)
  draft.move(0, 1, 2)
  assert.deepEqual(order(), ['A', 'CDB'])
  assert.deepEqual(draft.dirty.value, [false, true])
  draft.move(1, 0)
  assert.deepEqual(order(), ['AD', 'CB'])
  assert.deepEqual(draft.dirty.value, [true, true])
  draft.active.value = 0
  draft.undo()
  assert.equal(draft.active.value, 1)
  assert.deepEqual(order(), ['A', 'CDB'])
  draft.redo()
  assert.deepEqual(order(), ['AD', 'CB'])
  draft.reset()
  assert.equal(draft.changed.value, false)
  draft.undo()
  assert.deepEqual(order(), ['AD', 'CB'])
  assert.deepEqual(plan, [routeDay('A'), routeDay('B', 'C', 'D')])
})

test('停留时长可精确输入，同一次输入合并撤销，改动后清空重做', () => {
  const draft = useRouteDraft([routeDay('A', 'B')], 0, [])
  for (const value of ['', 1, 10, 105]) draft.resize(0, value, true)
  draft.endInput()
  assert.equal(stayTime(draft.today.value), '2 小时 45 分钟')
  draft.undo()
  assert.equal(draft.changed.value, false)
  assert.equal(draft.canUndo.value, false)
  draft.resize(0, 30)
  assert.equal(draft.canRedo.value, false)
  for (const value of ['', 0, 3.5, 721]) assert.equal(validMinutes(value), false)
  for (const value of [1, 720]) assert.equal(validMinutes(value), true)
})

test('保留锁定景点，阻止超出每日容量和组合重复景点', () => {
  const draft = useRouteDraft([routeDay('A', 'B'), routeDay('C','D','E','F','G','H')], 0, ['A'])
  draft.resize(0, 90)
  draft.move(0, 0, 1)
  draft.changeStop(0)
  draft.move(1, 1)
  assert.match(draft.importDay(routeDay('J').activities), /锁定/)
  draft.active.value = 1
  draft.changeStop(6, { id: 'Z', name: 'Z', minutes: 40 })
  assert.match(draft.importDay(routeDay('B').activities), /已在行程中/)
  assert.equal(draft.canUndo.value, false)
  draft.importDay(routeDay('K').activities)
  assert.equal(draft.today.value[0].id, 'K')
  draft.undo()
  assert.equal(draft.changed.value, false)
})

test('日历日期、房间数、人数和天数边界', () => {
  const plan = JSON.parse(fixture('request.json'))
  assert.equal(validatePlan(plan), undefined)
  assert.equal(lastTravelDate(plan.startDate, 3), '2030-04-03')
  assert.equal(validatePlan({ ...plan, dayNum: 1, checkOut: plan.checkIn }), undefined)
  assert.equal(validatePlan({ ...plan, dayNum: 14, people: 30, roomCount: 30 }), undefined)
  for (const fields of [{ dayNum: 0 }, { dayNum: 15 }, { people: 0 }, { people: 31 },
    { roomCount: 0 }, { roomCount: 3 }, { checkIn: '2030-03-31' }, { checkOut: '2030-04-04' },
    { checkIn: '2030-04-03', checkOut: '2030-04-02' }, { startDate: '2030-03-31T16:00:00.000Z' }]) {
    assert.ok(validatePlan({ ...plan, ...fields }))
  }
})

test('缺价不声称结余，零元与已知超额单独显示', () => {
  for (const missing of [['第1晚房价'], ['餐饮费用'], ['门票', '房价', '餐饮费用', '交通费用']]) {
    const partial = { missing, total: 0 }
    assert.equal(budgetLabel(partial), '已知小计')
    assert.doesNotMatch(budgetComparison(partial, 2000), /结余/)
    assert.match(budgetComparison({ ...partial, total: 2020, overBudget: 20 }, 2000), /已知超额 ¥20/)
  }
  const free = { total: 0, missing: [] }
  assert.equal(budgetLabel(free), '完整估算')
  assert.equal(budgetComparison(free, 100), '预算结余 ¥100')
  assert.equal(budgetComparison({ total: 50 }, 100), '')
})

test('预算占比和分项占比分开计算，超额时保留真实比例，零预算不做除法', () => {
  assert.deepEqual(budgetUsage(870, 2000), { width: '43.5%', label: '43.5%' })
  assert.deepEqual(budgetUsage(1250, 1000), { width: '100%', label: '125%' })
  assert.equal(budgetUsage(300, 0), null)
  assert.equal(budgetUsage(0), null)
  assert.equal(percent(1 / 10000), '<0.1%')
  assert.equal(percent(10001 / 10000), '>100%')
  assert.equal(money(135 / 2), '¥67.50')
  const breakdown = [{ category: '门票费用', amount: 0.1 }, { category: '交通费用', amount: 0.2 }]
  const rows = costRows({ total: 0.3, breakdown })
  assert.equal(rows[0].name, '交通费用')
  assert.equal(percent(rows[0].ratio), '66.7%')
  assert.equal(breakdown[0].amount, 0.1)
  assert.ok(costRows({ total: 1, breakdown }).every(row => row.ratio == null))
})

test('待确认、免费和缺少明细的旧行程不绘制虚假占比', () => {
  const summary = { total: 0, missing: [], breakdown: [
    { category: '餐饮费用', amount: null }, { category: '门票费用', amount: 0 },
    { category: '住宿费用', amount: -1 },
  ] }
  const rows = costRows(summary)
  assert.deepEqual(rows.map(row => row.amount), [0, null, null])
  assert.ok(rows.every(row => row.ratio == null))
  assert.equal(budgetLabel(summary), '已知小计')
  assert.equal(budgetComparison(summary, 200), '费用尚未算全')
  assert.deepEqual(costRows({ total: 5 }), [])
})
