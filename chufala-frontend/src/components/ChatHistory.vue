<template>
  <section class="sessions" aria-label="历史对话" @keydown.esc="escape">
    <header class="history-tools">
      <h2>历史对话<span v-if="items.length" aria-live="polite">{{ matches.length }} 条</span></h2>
      <div v-if="items.length" class="search">
        <el-icon><Search /></el-icon>
        <input ref="search" v-model="query" aria-label="搜索对话标题" placeholder="搜索对话标题" autocomplete="off">
        <button v-if="query" type="button" aria-label="清空搜索" @click="clearSearch"><el-icon><Close /></el-icon></button>
      </div>
    </header>
    <p v-if="loading" class="notice" role="status"><el-icon class="is-loading"><Loading /></el-icon>正在加载历史对话…</p>
    <p v-else-if="error" class="notice" role="alert">历史对话加载失败<button @click="emit('retry')">重试</button></p>
    <p v-else-if="generating" class="notice" role="status">回复生成中，完成后可切换或删除对话。</p>

    <div v-if="matches.length" ref="list" class="history-list">
      <section v-for="[label, rows] in groups" :key="label" class="day">
        <h3>{{ label }}</h3>
        <ul>
          <li v-for="row in rows" :key="row.item.id" :class="{ current: row.item.id === currentId, confirming: row.item.id === confirming }">
            <button class="open-session" :disabled="busy" :aria-current="row.item.id === currentId || undefined"
              :title="row.title" @click="emit('open', row.item.id)">
              <span class="symbol" :class="row.kind.tone">
                <el-icon v-if="row.item.id === pendingId" class="is-loading"><Loading /></el-icon>
                <el-icon v-else><component :is="row.kind.icon" /></el-icon>
              </span>
              <span class="subject">{{ row.title }}</span>
              <span v-if="row.item.id === currentId" class="active-label">当前</span>
              <time v-if="row.time" :datetime="row.item.createTime" :title="row.fullTime">{{ row.time }}</time>
            </button>
            <div v-if="row.item.id === confirming" class="confirm-actions">
              <button class="confirm" :disabled="busy" @click="confirmDelete(row.item.id)">确认删除</button>
              <button class="cancel" :disabled="busy" @click="cancelDelete">取消</button>
            </div>
            <button v-else class="remove" :disabled="busy" :aria-label="'删除会话 ' + row.title + ' ' + row.fullTime" title="删除会话"
              @click="askDelete(row.item.id)">
              <el-icon><Delete /></el-icon>
            </button>
          </li>
        </ul>
      </section>
    </div>
    <div v-else-if="!loading && !error" class="empty" role="status">
      <el-icon><Search v-if="keyword" /><ChatDotRound v-else /></el-icon>
      <h3>{{ keyword ? '没有匹配的对话' : '暂无对话' }}</h3>
      <button v-if="keyword" @click="clearSearch">查看全部对话</button>
      <p v-else>向旅行顾问提问后，可以在这里继续对话。</p>
    </div>
  </section>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, watch } from 'vue'
import dayjs from 'dayjs'
import {
  ChatDotRound, Close, Delete, Guide, House, Loading, Location, Picture, Search, Umbrella, Wallet,
} from '@element-plus/icons-vue'

interface Session {
  id: string
  title: string
  createTime?: string
}
const props = defineProps<{
  items: Session[]
  currentId: string | null
  pendingId: string | null
  loading: boolean
  error: boolean
  generating: boolean
}>()
const emit = defineEmits<{ open: [id: string], remove: [id: string], retry: [] }>()
const busy = computed(() => props.generating || !!props.pendingId)
const search = ref<HTMLInputElement>()
const list = ref<HTMLElement>()
const query = ref('')
const keyword = computed(() => query.value.trim().toLowerCase())
const confirming = ref<string | null>(null)

// 图标只用于快速辨认标题，不改变历史顺序，也不需要逐个读取会话正文。
const topics = [
  { pattern: /天气|下雨|避雨|下雪|气温|预报|雾凇/, icon: Umbrella, tone: 'sky' },
  { pattern: /酒店|住宿|民宿|订房|房型/, icon: House, tone: 'sand' },
  { pattern: /预算|费用|花费|价格|多少钱/, icon: Wallet, tone: 'sand' },
  { pattern: /交通|火车|高铁|地铁|公交|自驾|出发|航班|缆车|怎么去/, icon: Guide, tone: 'blue' },
  { pattern: /照片|图片|识图/, icon: Picture, tone: 'green' },
  { pattern: /景点|景区|行程|旅游|游玩|好玩|攻略|路线|山|湖|古镇/, icon: Location, tone: 'green' },
]
const fallback = { icon: ChatDotRound, tone: 'blue' }
const rows = computed(() => {
  const today = dayjs().startOf('day')
  return props.items.map(item => {
    const title = item.title?.trim().replace(/\s+/g, ' ').replace(/\.{3}$/, '…') || '未命名对话'
    const kind = topics.find(topic => topic.pattern.test(title)) ?? fallback
    const date = dayjs(item.createTime || null)
    const age = today.diff(date.startOf('day'), 'day')
    const label = !date.isValid() ? '时间未知' : age === 0 ? '今天' : age === 1 ? '昨天'
      : age > 1 && age < 7 ? '近 7 天' : date.format('YYYY 年 M 月')
    const time = date.isValid() ? date.format(age === 0 || age === 1 ? 'HH:mm' : 'MM/DD HH:mm') : ''
    return { item, title, kind, label, time, fullTime: time ? date.format('YYYY-MM-DD HH:mm:ss') : '' }
  })
})
const matches = computed(() => rows.value.filter(row => row.title.toLowerCase().includes(keyword.value)))
const groups = computed(() => {
  const result = new Map<string, typeof rows.value>()
  for (const row of matches.value) {
    if (!result.has(row.label)) result.set(row.label, [])
    result.get(row.label)!.push(row)
  }
  return result
})

watch(query, () => {
  confirming.value = null
  if (list.value) list.value.scrollTop = 0
})
function clearSearch() {
  query.value = ''
  search.value?.focus()
}
function askDelete(id: string) {
  confirming.value = id
  nextTick(() => list.value?.querySelector<HTMLButtonElement>('.cancel')?.focus())
}
function confirmDelete(id: string) {
  confirming.value = null
  emit('remove', id)
}
function cancelDelete() {
  const row = list.value?.querySelector('.confirming')
  confirming.value = null
  nextTick(() => row?.querySelector<HTMLButtonElement>('.remove')?.focus())
}
function escape(event: KeyboardEvent) {
  if (event.isComposing || (!confirming.value && !query.value)) return
  event.stopPropagation()
  if (confirming.value) cancelDelete()
  else clearSearch()
}
</script>

<style scoped>
.sessions { height: 100%; display: flex; flex-direction: column; color: var(--journal-ink); }
h2, h3, p, ul { margin: 0; }
button, input { font: inherit; color: inherit; padding: 0; border: none; background: none; }
button { display: inline-flex; justify-content: center; align-items: center; cursor: pointer; }
button:disabled { cursor: wait; }
button:focus-visible { outline: 2px solid var(--journal-blue); outline-offset: -2px; }
.history-tools {
  display: flex; align-items: center; justify-content: space-between; gap: 12px;
  padding: 24px var(--chat-gutter) 12px;
}
h2 { display: flex; align-items: center; gap: 10px; font-size: 22px; line-height: 1.4; }
h2 span { font-size: 13px; font-weight: 400; color: #62768e; }
.search {
  display: flex; align-items: center; gap: 8px; width: min(46%, 270px); height: 38px;
  padding: 0 4px 0 12px; border: 1px solid #e0e8f2; background: #f6f9fc; border-radius: 12px;
  color: #647b96; font-size: 17px;
}
.search:focus-within { border-color: #82abfa; background: white; box-shadow: 0 0 0 3px #eff5ff; }
.search input { min-width: 0; flex: 1; height: 100%; outline: none; font-size: 14px; color: var(--journal-ink); }
.search input::placeholder { color: #6a7f97; }
.search button { flex: none; width: 30px; height: 30px; border-radius: 9px; }
.search button:hover, .cancel:hover { background: #e7eef8; }

.history-list {
  overflow-y: auto; overscroll-behavior: contain; scrollbar-width: thin;
  padding: 0 var(--chat-gutter) 16px; scroll-padding-top: 40px;
}
.day + .day { margin-top: 12px; }
.day h3 {
  position: sticky; top: 0; z-index: 1; background: white;
  display: flex; align-items: center; gap: 14px; padding-block: 10px 7px;
  color: #5d728b; font-size: 13px; font-weight: 600;
}
.day h3::after { content: ''; height: 1px; background: #e8eef5; flex: 1; }
ul { list-style: none; padding: 0; }
li { display: flex; align-items: center; padding-right: 6px; border-radius: 13px; }
li + li { margin-top: 2px; }
li:hover, li:focus-within { background: #f5f8fc; }
li.current { background: #eef5ff; }
.open-session {
  min-width: 0; flex: 1; justify-content: flex-start; gap: 12px; min-height: 52px;
  padding: 6px 12px 6px 10px; border-radius: 12px; text-align: left;
}
.symbol {
  display: grid; place-items: center; flex: none; width: 32px; height: 32px; border-radius: 10px; font-size: 17px;
}
.blue { color: #3868bc; background: #ebf2ff; }
.sky { color: #24759b; background: #e5f5fb; }
.green { color: #177e73; background: #e5f6f1; }
.sand { color: #a26617; background: #fff3dc; }
.subject { overflow: hidden; white-space: nowrap; text-overflow: ellipsis; font-weight: 500; }
.current .subject { color: #174fac; font-weight: 600; }
.current .symbol { background: var(--journal-blue); color: white; }
.active-label { flex: none; padding: 1px 6px; border-radius: 5px; font-size: 11px; color: #1756bd; background: #dceaff; }
time { margin-left: auto; white-space: nowrap; color: #657c95; font-size: 13px; }
.remove { width: 36px; height: 36px; border-radius: 10px; color: #677f9a; font-size: 16px; }
.remove:enabled:hover { background: #ffe9e7; color: #bb382b; }
@media (hover: hover) and (pointer: fine) and (min-width: 761px) {
  li:not(:hover, :focus-within) .remove { opacity: 0; }
}
li.confirming { background: #fff6f4; }
.confirm-actions { display: flex; align-items: center; gap: 4px; }
.confirm-actions button { padding: 0 10px; min-height: 34px; font-size: 13px; border-radius: 9px; }
.confirm { background: #be3c30; color: white; font-weight: 600; }
.confirm:hover { background: #a42f27; }

.empty, .notice { color: #5d728b; font-size: 14px; }
.empty { margin: auto; padding: 0 var(--chat-gutter) 36px; text-align: center; }
.empty .el-icon { padding: 12px; box-sizing: content-box; font-size: 26px; color: #316bd6; background: #eff5ff; border-radius: 16px; }
.empty h3 { margin: 10px 0 5px; font-size: 18px; color: var(--journal-ink); }
.notice { display: flex; align-items: center; gap: 8px; margin: 8px var(--chat-gutter); }
.notice button, .empty button { color: var(--journal-blue); min-height: 36px; font-weight: 600; }
@media (max-width: 600px) {
  .history-tools { padding-block: 14px 6px; flex-direction: column; align-items: stretch; gap: 10px; }
  h2 { font-size: 19px; }
  .search { width: 100%; }
  .search input { font-size: 16px; }
  .open-session {
    display: grid; grid-template-columns: 32px minmax(0, 1fr) auto; column-gap: 9px; row-gap: 1px;
    padding: 8px 6px; font-size: 14px; min-height: 58px;
  }
  .symbol { grid-row: 1 / 3; }
  .subject { grid-column: 2 / -1; }
  .active-label { grid-column: 3; grid-row: 2; justify-self: end; }
  time { grid-column: 2; grid-row: 2; margin: 0; font-size: 12px; }
  li { padding-right: 2px; }
  .remove { width: 40px; height: 40px; }
  li.confirming { flex-wrap: wrap; }
  .confirm-actions { width: 100%; justify-content: flex-end; padding: 0 6px 8px; }
  .confirm-actions button { min-height: 38px; }
}
</style>
