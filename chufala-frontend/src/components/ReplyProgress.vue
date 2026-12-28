<template>
  <div v-if="rows.length || current" class="reply-progress">
    <button v-if="rows.length" class="progress-toggle" type="button" :aria-expanded="open"
      :aria-controls="listId" @click="toggle">
      <span>{{ title }}</span>
      <svg viewBox="0 0 16 16" aria-hidden="true" :class="{ up: open }"><path d="m4 6 4 4 4-4" /></svg>
    </button>
    <ol v-show="open || !rows.length" :id="listId" aria-label="处理过程">
      <li v-for="(row, index) in rows" :key="index" :class="{ live: row.live }">
        <svg viewBox="0 0 20 20" aria-hidden="true">
          <template v-if="row.kind === 'KNOWLEDGE'">
            <circle cx="10" cy="10" r="8" /><ellipse cx="10" cy="10" rx="3.5" ry="8" /><path d="M2 10h16" />
          </template>
          <path v-else-if="row.kind === 'WEATHER'" d="M6 15a4 4 0 0 1-.4-8 5 5 0 0 1 9.6 1A3.5 3.5 0 0 1 15 15Z" />
          <path v-else-if="row.kind === 'ATTRACTIONS' || row.kind === 'HOTELS'"
            d="M10 18S4 12 4 8a6 6 0 1 1 12 0c0 4-6 10-6 10Zm2-10a2 2 0 1 1-4 0 2 2 0 0 1 4 0Z" />
          <circle v-else cx="10" cy="10" r="4.5" />
        </svg>
        {{ row.label }}
      </li>
      <li v-if="current && !running" class="live">
        <svg viewBox="0 0 20 20" aria-hidden="true"><circle cx="10" cy="10" r="4.5" /></svg>
        {{ current }}
      </li>
      <li v-else-if="completed && reply.content">
        <svg viewBox="0 0 20 20" aria-hidden="true"><circle cx="10" cy="10" r="4.5" /></svg>
        已生成回复
      </li>
    </ol>
    <span class="sr-only" role="status">{{ current || title }}</span>
  </div>
</template>

<script setup lang="ts">
import { computed, ref, useId, watch } from 'vue'
import type { AssistantReply } from '@/utils/chatStream'
import { progressRows } from '@/utils/chatProgress'

const props = defineProps<{ reply: AssistantReply, active: boolean, sending?: boolean }>()
const emit = defineEmits<{ expand: [] }>()
const listId = useId()
const status = computed(() => props.reply.generationStatus)
const completed = computed(() => status.value === 'COMPLETED')
const live = computed(() => status.value === 'GENERATING' && props.active)
const open = ref(live.value)
watch(live, value => { open.value = value })
function toggle() {
  open.value = !open.value
  if (open.value) emit('expand')
}

const steps = computed(() => progressRows(props.reply.progress ?? []))
const last = computed(() => steps.value[steps.value.length - 1])
const running = computed(() => last.value?.state === 'RUNNING')
const current = computed(() => {
  if (props.sending) return '正在发送…'
  if (!live.value) return ''
  if (props.reply.connection === 'reconnecting') return '正在重新连接…'
  if (props.reply.stopping) return '正在停止…'
  if (running.value) return `正在${last.value!.label}…`
  if (steps.value.length) return props.reply.content ? '正在生成回复…' : '正在整理回复…'
  return props.reply.content ? '' : '正在准备回复…'
})
const rows = computed(() => steps.value.map(row => {
  if (row.state !== 'RUNNING') return { ...row, live: false }
  const interrupted = status.value === 'CANCELLED' ? '已取消' : status.value === 'FAILED' ? '已中断' : '结果未知'
  return { ...row, live: live.value, label: current.value || `${row.label} · ${interrupted}` }
}))
const title = computed(() => {
  if (live.value) return open.value ? '处理过程' : current.value
  if (status.value === 'CANCELLED') return '已取消'
  if (status.value === 'FAILED') return '生成失败'
  if (!completed.value) return props.reply.connection === 'disconnected' ? '连接中断' : '上次进度'
  if (running.value) return '处理记录'
  return rows.value.some(row => row.state === 'UNAVAILABLE') ? '已处理 · 部分查询不可用' : '已处理'
})
</script>

<style scoped>
.reply-progress {
  width: 100%;
  min-width: 0;
  color: #697480;
  font-size: 13px;
  line-height: 1.55;
  font-weight: 400;
}
.reply-progress .progress-toggle {
  display: flex;
  align-items: center;
  justify-content: flex-start;
  width: 100%;
  min-height: 32px;
  gap: 5px;
  padding: 0;
  border: none;
  border-radius: 0;
  background: transparent;
  color: inherit;
  font: inherit;
  cursor: pointer;
}
.progress-toggle::after { content: ''; flex: 1; height: 1px; margin-left: 7px; background: #e7eaed; }
.reply-progress .progress-toggle:hover { color: #3e4b58; background: transparent; }
.progress-toggle:focus-visible { outline: 2px solid #91aec6; outline-offset: 1px; }
svg { flex: none; width: 16px; height: 16px; fill: none; stroke: currentColor; stroke-width: 1.4; stroke-linecap: round; stroke-linejoin: round; }
.progress-toggle svg { width: 14px; height: 14px; }
.up { transform: rotate(180deg); }
ol { list-style: none; margin: 0; padding: 2px 0 4px; }
li { display: flex; position: relative; align-items: center; gap: 9px; min-height: 30px; }
li:not(:last-child)::after { content: ''; position: absolute; top: calc(50% + 10px); bottom: -5px; left: 7.5px; width: 1px; background: #dde2e6; }
li svg { color: #87919b; }
.live { color: #55616e; }
.live svg { animation: breathe 1.6s ease-in-out infinite; }
@keyframes breathe { 50% { opacity: .35; } }
@media (prefers-reduced-motion: reduce) { .live svg { animation: none; } }
@media (max-width: 600px) {
  .reply-progress { font-size: 12px; }
  li { min-height: 26px; gap: 7px; }
}
.sr-only { position: absolute; width: 1px; height: 1px; overflow: hidden; clip-path: inset(50%); white-space: nowrap; }
</style>
