<template>
  <div v-if="rows.length || current" class="reply-progress">
    <button v-if="rows.length" class="progress-toggle" type="button" :aria-expanded="open"
      :aria-controls="listId" :title="timing" @click="toggle">
      <span>{{ title }}</span>
      <svg class="caret" viewBox="0 0 16 16" aria-hidden="true" :class="{ up: open }">
        <path d="m4 6 4 4 4-4" />
      </svg>
      <span v-if="live && !open" class="compact" :class="{ sweep: moving }">
        <ChatStepIcon :kind="running ? last?.kind : undefined" active :moving="moving" />{{ current }}
      </span>
    </button>
    <Transition name="fold">
      <ol v-show="!rows.length || open" :id="listId" aria-label="处理过程">
        <li v-for="(row, index) in rows" :key="index" :data-kind="row.kind"
          :class="{ live: row.live, thinking: row.kind === 'THINKING' }">
          <button v-if="row.details" class="step-toggle step-line" type="button"
            :class="row.kind === 'THINKING' ? 'round-toggle' : 'tool-toggle'"
            :aria-controls="`${listId}-round-${index}`" :aria-expanded="row.expanded"
            :aria-label="row.kind === 'THINKING' ? `第 ${row.round} 轮，${row.label}` : row.label"
            :title="row.duration && `用时 ${row.duration}`" @click="toggleStep(index)">
            <ChatStepIcon :kind="row.kind" :active="row.live" :moving="row.live && moving" />
            <span :class="{ sweep: row.live && moving }">{{ row.label }}</span>
            <svg class="caret" viewBox="0 0 16 16" aria-hidden="true" :class="{ up: row.expanded }">
              <path d="m4 6 4 4 4-4" />
            </svg>
          </button>
          <div v-else class="step-line">
            <ChatStepIcon :kind="row.kind" :active="row.live" :moving="row.live && moving" />
            <span :class="{ sweep: row.live && moving }">{{ row.label }}</span>
          </div>
          <Transition name="fold">
            <div v-if="row.details" v-show="row.expanded" :id="`${listId}-round-${index}`">
              <ChatBrief v-if="row.summary" :text="row.summary" class="summary"
                :reveal="open && row.expanded && row.round === thoughts.length && (moving || lingering)"
                :class="{ writing: row.live && moving }" :aria-label="`第 ${row.round} 轮思考摘要`" />
              <div v-if="row.items?.length" class="results" role="group" :aria-label="`${row.label}的结果`">
                <span v-if="row.kind === 'TRIP'" class="result-caption">建议路线</span>
                <span v-for="item in row.items.slice(0, showAll[index] ? undefined : previewCount)"
                  :key="item" class="result-chip result">
                  <ChatStepIcon :kind="row.kind" />{{ item }}
                </span>
                <button v-if="row.items.length > previewCount" type="button" class="result-chip more"
                  :aria-expanded="!!showAll[index]" :aria-label="showAll[index] ? '收起更多结果' : `再显示 ${row.items.length - previewCount} 项`"
                  @click="toggleMore(index)">{{ showAll[index] ? '收起' : `+${row.items.length - previewCount}` }}</button>
              </div>
              <div v-else-if="row.duration" class="duration">用时 {{ row.duration }}</div>
            </div>
          </Transition>
        </li>
        <li v-if="current && !running" class="step-line live">
          <ChatStepIcon /><span :class="{ sweep: moving }">{{ current }}</span>
        </li>
        <li v-else-if="completed && reply.content" class="step-line">
          <ChatStepIcon />已生成回复
        </li>
      </ol>
    </Transition>
    <span class="sr-only" role="status">{{ current || title }}</span>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, useId, watch } from 'vue'
import ChatStepIcon from './ChatStepIcon.vue'
import ChatBrief from './ChatBrief.vue'
import type { AssistantReply } from '@/utils/chatStream'
import { progressRows, thinkingTime } from '@/utils/chatProgress'

const props = defineProps<{ reply: AssistantReply, active: boolean, sending?: boolean }>()
const emit = defineEmits<{ expand: [] }>()
const listId = useId()
const status = computed(() => props.reply.generationStatus)
const completed = computed(() => status.value === 'COMPLETED')
const live = computed(() => status.value === 'GENERATING' && props.active)
const steps = computed(() => progressRows(props.reply.progress ?? []))
const thoughts = computed(() => props.reply.progress?.filter(step => step.kind === 'THINKING') ?? [])
const last = computed(() => steps.value[steps.value.length - 1])
const running = computed(() => last.value?.state === 'RUNNING')
const open = ref(live.value)
const choices = ref<Record<number, boolean>>({})
const showAll = ref<Record<number, boolean>>({})
const previewCount = 4
// 很短的回答可能与最后一段摘要同时到达。正文立即展示，只延后自动收起。
let lastUpdate = 0
let foldTimer: ReturnType<typeof setTimeout> | undefined
const lingering = ref(false)
watch(() => last.value?.summary, text => { if (text) lastUpdate = Date.now() })
function clearFold() {
  clearTimeout(foldTimer)
  lingering.value = false
}
onBeforeUnmount(clearFold)
watch(live, value => {
  clearFold()
  const delay = lastUpdate + 1800 - Date.now()
  if (!value && completed.value && last.value?.summary && open.value && delay > 0 &&
      choices.value[steps.value.length - 1] !== false) {
    lingering.value = true
    foldTimer = setTimeout(() => {
      lingering.value = false
      open.value = false
    }, delay)
  } else open.value = value
})
function toggle() {
  clearFold()
  open.value = !open.value
  if (open.value) emit('expand')
}
function keepOpen() {
  if (lingering.value) {
    choices.value[steps.value.length - 1] = true
    clearFold()
  }
}
function toggleStep(index: number) {
  keepOpen()
  choices.value[index] = !rows.value[index]!.expanded
  if (choices.value[index]) emit('expand')
}
function toggleMore(index: number) {
  keepOpen()
  showAll.value[index] = !showAll.value[index]
  if (showAll.value[index]) emit('expand')
}
const moving = computed(() => (live.value || props.sending) && !props.reply.connection && !props.reply.stopping)
const current = computed(() => {
  if (props.sending) return '正在发送…'
  if (!live.value) return ''
  if (props.reply.connection === 'reconnecting') return '正在重新连接…'
  if (props.reply.stopping) return '正在停止…'
  if (running.value) return last.value!.kind === 'THINKING' ? '正在思考' : `正在${last.value!.label}…`
  if (steps.value.length) return props.reply.content ? '正在生成回复…' : '正在整理回复…'
  return props.reply.content ? '' : '正在准备回复…'
})
const rows = computed(() => {
  const interrupted = status.value === 'CANCELLED' ? '已取消' : status.value === 'FAILED' ? '已中断' : '结果未知'
  let round = 0
  return steps.value.map((row, index) => {
    if (row.kind === 'THINKING') round++
    const pending = row.state === 'RUNNING'
    const active = pending && live.value
    return {
      ...row, round, live: active, details: !!(row.summary || row.items?.length || row.duration),
      expanded: choices.value[index] ?? (!row.summary ||
        ((live.value || lingering.value) && round === thoughts.value.length)),
      label: pending ? current.value || `${row.label} · ${interrupted}` : row.label
    }
  })
})
const timing = computed(() => {
  const rounds = thoughts.value.filter(step => step.state === 'DONE')
  const elapsed = rounds.reduce((sum, step) => sum + step.elapsedMs!, 0)
  return rounds.length ? `思考 ${rounds.length} 次，共 ${thinkingTime(elapsed)}` : undefined
})
const title = computed(() => {
  if (live.value) return '处理过程'
  if (status.value === 'CANCELLED') return '已取消'
  if (status.value === 'FAILED') return '生成失败'
  if (!completed.value) return props.reply.connection === 'disconnected' ? '连接中断' : '上次进度'
  if (running.value) return '处理记录'
  return rows.value.some(row => row.kind !== 'THINKING' && row.state === 'UNAVAILABLE')
    ? '已处理 · 部分查询不可用' : '已处理'
})
</script>

<style scoped>
.reply-progress {
  width: 100%;
  min-width: 0;
  --indent: 24px;
  --row: 32px;
  color: #696d74;
  font-size: 14px;
  line-height: 1.55;
  font-weight: 400;
}
.reply-progress .progress-toggle, .reply-progress .step-toggle {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  width: 100%;
  min-height: var(--row);
  gap: 3px;
  padding: 0;
  border: none;
  border-radius: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  cursor: pointer;
  text-align: left;
  overflow-wrap: anywhere;
}
.progress-toggle::after { content: ''; flex: 1; height: 1px; margin-left: 8px; background: #edeef0; }
.compact { display: inline-flex; align-items: center; gap: 5px; padding-left: 6px; }
.compact .step-icon { color: #696d74; }
.reply-progress button:enabled:hover { color: #393e45; background: transparent; }
.reply-progress :focus-visible { outline: 2px solid #91aec6; outline-offset: 1px; }
.caret { flex: none; width: 14px; height: 14px; fill: none; stroke: currentColor; stroke-width: 1.3; stroke-linecap: round; stroke-linejoin: round; }
.up { transform: rotate(180deg); }
.step-toggle .step-icon { margin-right: calc(var(--indent) - 19px); }
ol { list-style: none; margin: 0; padding: 0 0 3px; }
li { position: relative; }
.step-line { display: flex; align-items: center; gap: calc(var(--indent) - 16px); min-height: var(--row); }
li:not(:last-child)::after {
  content: ''; position: absolute; left: 7.5px; width: 1px; pointer-events: none;
  top: calc(var(--row) / 2 + 10px); bottom: calc(10px - var(--row) / 2); background: #e4e5e8;
}
.summary {
  margin: 2px 1px 7px var(--indent);
  padding: 9px 13px;
  max-height: 8.5em;
  overflow-y: auto;
  overflow-wrap: anywhere;
  border: 1px solid #e6e8eb;
  border-radius: 10px;
  background: #fff;
  color: #424952;
  line-height: 1.7;
  white-space: pre-wrap;
  scrollbar-width: thin;
  scrollbar-color: #c8cdd2 transparent;
}
.results { display: flex; flex-wrap: wrap; align-items: center; gap: 5px; padding: 1px 0 6px var(--indent); }
.result-chip {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  border: 1px solid #e9eaec;
  border-radius: 20px;
  background: #f6f7f8;
  padding: 3px 9px;
  font-size: 12px;
  line-height: 18px;
  color: #545961;
  white-space: nowrap;
}
.result-chip svg { width: 14px; height: 14px; color: #697681; }
.result { max-width: 100%; box-sizing: border-box; white-space: normal; overflow-wrap: anywhere; border-radius: 13px; }
.results .step-icon { flex: none; }
[data-kind="ATTRACTIONS"] .result .step-icon { color: #478578; }
[data-kind="WEATHER"] .result .step-icon { color: #467bac; }
[data-kind="KNOWLEDGE"] .result .step-icon { color: #6162a1; }
.result-caption, .duration { font-size: 12px; color: #737981; }
.duration { padding: 0 0 6px var(--indent); }
.reply-progress .more { cursor: pointer; font-family: inherit; font-variant-numeric: tabular-nums; }
.reply-progress .more:enabled:hover { background: #eceef1; }
.smart-assistant .results { gap: 4px; }
.smart-assistant .result-chip { gap: 3px; padding-inline: 5px; }
.smart-assistant .result-chip svg { width: 13px; height: 13px; }
@media (prefers-reduced-motion: no-preference) {
  .caret { transition: transform .18s ease; }
  .writing::after {
    content: ''; display: inline-block; width: 2px; height: 1em; margin-left: 2px;
    vertical-align: -.12em; background: #80919f; animation: blink 1s ease-in-out infinite;
  }
  @keyframes blink { 50% { opacity: .15; } }
  .fold-enter-active { animation: reveal .22s ease-out; }
  .fold-leave-active {
    interpolate-size: allow-keywords;
    overflow: hidden;
    transition: height .2s ease, opacity .14s ease;
  }
  .fold-leave-to { height: 0; opacity: 0; }
  @keyframes reveal { from { opacity: 0; transform: translateY(3px); } }
}
@media (prefers-reduced-motion: no-preference) and (forced-colors: none) {
  @supports (background-clip: text) or (-webkit-background-clip: text) {
    .sweep {
      background: linear-gradient(105deg, #73767b 36%, #22262b 48% 52%, #73767b 64%) 100% 0 / 300% 100%;
      -webkit-background-clip: text;
      background-clip: text;
      color: transparent;
      animation: sweep 1.9s linear infinite;
    }
    @keyframes sweep { to { background-position: 0 0; } }
  }
}
@media (max-width: 600px) {
  .reply-progress { font-size: 13px; --row: 30px; --indent: 22px; }
  .result-chip { padding: 2px 7px; }
}
.sr-only { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
</style>
