<template>
  <div class="markdown-body">
    <div ref="body" class="reply-text" v-html="html"></div>
    <Teleport v-for="group in galleries" :key="group.items[0]!.url" :to="group.target">
      <div v-if="group.visible.length" class="reply-photos"
        :class="['count-' + group.visible.length, { inline: galleries.length > 1 }]">
        <figure v-for="photo in group.visible" :key="photo.url">
          <img :src="photo.url + thumbnail" :alt="photo.name" loading="lazy" decoding="async"
            referrerpolicy="no-referrer" @error="failed.add(photo.url)" />
          <figcaption>{{ photo.name }}</figcaption>
        </figure>
      </div>
      <p v-if="group.missing.length" class="photo-error" role="status">
        {{ group.missing.join('、') }} · 图片暂不可用
      </p>
      <button v-if="group.toggle" class="photo-toggle" type="button" :aria-expanded="expanded"
        @click="expanded = !expanded">
        {{ expanded ? '收起图片' : '展开其余 ' + (photos.length - previewSize) + ' 张' }}
      </button>
    </Teleport>
  </div>
</template>

<script setup lang="ts">
import { computed, reactive, ref, shallowRef, watch } from 'vue'
import DOMPurify from 'dompurify'
import type { AssistantReply } from '@/utils/chatStream'
import { renderChatMarkdown } from '@/utils/chatMarkdown'
import { weatherIcon } from '@/utils/weather'
import { previewSize } from '@/utils/chatPhotos'
import { placePhotos, type PhotoGroup } from '@/utils/chatPhotoPlacement'

const props = defineProps<{ reply: AssistantReply }>()
const html = computed(() => DOMPurify.sanitize(
  renderChatMarkdown(props.reply.content || '', props.reply.generationStatus === 'GENERATING'),
  {
    ALLOWED_TAGS: ['div', 'p', 'br', 'em', 'strong', 's', 'ol', 'li', 'ul', 'blockquote', 'pre', 'code',
      'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr', 'table', 'thead', 'tbody', 'th', 'td', 'tr', 'a'],
    ALLOWED_ATTR: ['href', 'rel', 'target', 'title', 'start', 'scope', 'role', 'tabindex'],
  },
))
// 原始地址已在历史和 SSE 的共同边界校验。失败不重试原大图，不请求替代图源。
const thumbnail = '?x-oss-process=image/resize,m_lfit,w_720,h_540/quality,q_80/format,webp'
const failed = reactive(new Set<string>())
const photos = computed(() => props.reply.generationStatus === 'COMPLETED' ? props.reply.photos ?? [] : [])
const body = ref<HTMLElement>()
const expanded = ref(false)
const groups = shallowRef<PhotoGroup[]>([])
// v-html 在续写时替换全部子节点。正文只追加，按表格顺序恢复横向阅读位置。
const tables = () => body.value?.querySelectorAll<HTMLElement>('[data-reply-table]') ?? []
let scrollOffsets: number[] = []
watch(html, () => {
  scrollOffsets = Array.from(tables(), table => table.scrollLeft)
})
watch([body, html], () => {
  tables().forEach((table, index) => {
    const offset = scrollOffsets[index]
    if (offset) table.scrollLeft = offset
    // 仅匹配项目内已有的天气图标，其他描述保持原文。
    table.querySelectorAll<HTMLElement>('td[data-weather]').forEach(cell => {
      const icon = weatherIcon(cell.textContent ?? '')
      if (icon) cell.style.setProperty('--weather-icon', 'url("' + icon + '")')
    })
  })
}, { flush: 'post' })

// 等净化后的正文落入页面，再将 Vue 图片组件挂到实际匹配的段落旁。流式增量不创建图片。
watch([body, html, photos], ([root, , items], _, onCleanup) => {
  if (!root || !items.length) {
    groups.value = []
    return
  }
  const placed = placePhotos(root, items)
  groups.value = placed
  onCleanup(() => placed.forEach(group => group.target.remove()))
}, { flush: 'post' })

const galleries = computed(() => groups.value.map(group => {
  const remaining = previewSize - group.offset
  const items = expanded.value ? group.items : group.items.slice(0, Math.max(0, remaining))
  return {
    ...group,
    toggle: photos.value.length > previewSize && remaining > 0 && remaining <= group.items.length,
    visible: items.filter(p => !failed.has(p.url)),
    missing: items.filter(p => failed.has(p.url)).map(p => p.name),
  }
}))
</script>

<style scoped>
.markdown-body {
  min-width: 0;
  max-width: 100%;
  overflow-wrap: anywhere;
  line-height: 1.8;
  color: var(--c-ink-2);
}
.reply-text :deep(p) { margin: .7em 0; }
.reply-text :deep(:is(h1, h2, h3, h4, h5, h6)) {
  margin: 1.25em 0 .55em;
  color: var(--c-ink);
  font-size: 1.04em;
  font-weight: 650;
  line-height: 1.5;
  text-wrap: pretty;
}
.reply-text :deep(h1) { font-size: 1.45em; }
.reply-text :deep(h2) { font-size: 1.3em; }
.reply-text :deep(h3) { font-size: 1.13em; }
.reply-text :deep(strong) { color: var(--c-ink); font-weight: 600; }
.reply-text :deep(:is(ul, ol)) { margin: .6em 0 1em; padding-left: 1.45em; }
.reply-text :deep(li + li) { margin-top: .4em; }
.reply-text :deep(li::marker) { color: var(--c-ink-3); }
.reply-text :deep(li > :is(ul, ol, p)) { margin-block: .3em; }
.reply-text :deep(a) {
  color: var(--c-primary-700);
  text-underline-offset: .18em;
  text-decoration-color: var(--c-primary-200);
}
.reply-text :deep(a:hover) { text-decoration-color: currentColor; }
.reply-text :deep(hr) { margin: 1.5em 0; border: 0; border-top: 1px solid var(--c-line); }
.reply-text :deep(blockquote) {
  margin: 1em 0;
  padding: .2em 1em;
  border-left: 3px solid var(--c-primary-200);
  color: var(--c-ink-2);
  font-size: .95em;
  background: var(--c-bg-sub);
}
.reply-text :deep(code) {
  font: .9em/1.6 var(--font-mono);
  padding: .12em .32em;
  border-radius: var(--r-xs);
  background: var(--c-bg-mute);
}
.reply-text :deep(pre) {
  padding: .8em 1em;
  border-radius: var(--r-sm);
  background: var(--c-bg-sub);
  overflow-x: auto;
}
.reply-text :deep(pre code) { padding: 0; background: transparent; }

.reply-text :deep([data-reply-table]) {
  container-type: inline-size;
  margin: .75em 0 1em;
  overflow-x: auto;
  overscroll-behavior-x: contain;
  scrollbar-width: thin;
  scrollbar-color: var(--c-line) transparent;
  border: 1px solid var(--c-line);
  border-radius: var(--r-md);
  background: var(--c-bg);
}
.reply-text :deep([data-reply-table]:focus-visible) { outline: 2px solid var(--c-primary-300); outline-offset: 2px; }
.reply-text :deep(table) {
  width: 100%;
  border-spacing: 0;
  font-size: .94em;
  font-variant-numeric: tabular-nums;
  line-height: 1.55;
}
.reply-text :deep(:is(th, td)) {
  min-width: 5.6em;
  padding: .72em 1.15em;
  text-align: left;
  vertical-align: top;
}
.reply-text :deep(th) {
  padding-block: .65em;
  background: var(--c-bg-mute);
  font-weight: 600;
  text-wrap: balance;
}
.reply-text :deep(td) { border-top: 1px solid var(--c-line); }
.reply-text :deep(td:first-child) { color: var(--c-ink); font-weight: 500; }
.reply-text :deep([data-align="center"]) { text-align: center; }
.reply-text :deep([data-align="right"]) { text-align: right; }
.reply-text :deep(td[data-weather][style]::before) {
  content: '';
  display: inline-block;
  width: 1.35em;
  height: 1.35em;
  margin-right: .45em;
  vertical-align: -.3em;
  background: var(--weather-icon) center / contain no-repeat;
}
@media (hover: hover) {
  .reply-text :deep(tbody tr:hover) { background: var(--c-bg-sub); }
}
@container (max-width: 480px) {
  .reply-text :deep(table) { font-size: 13px; }
  .reply-text :deep(:is(th, td)) { min-width: 4.8em; padding: .65em .6em; }
}
@container (max-width: 270px) {
  .reply-text :deep(:is(th, td)) { min-width: 4em; padding-inline: .4em; }
}
/* 多列对照表给短表头留出四个汉字，长说明单独扩宽，避免逐字换行。 */
.reply-text :deep(table:has(th:nth-child(5)) :is(th, td)) {
  min-width: 5.8em;
  padding-inline: .8em;
}
.reply-text :deep(table:has(th:nth-child(5)) [data-long]) { min-width: 14em; }
@container (max-width: 640px) {
  .reply-text :deep(table:has(th:nth-child(5)) :is(th, td):first-child) {
    position: sticky;
    left: 0;
    max-width: 32cqi;
    border-right: 1px solid var(--c-line);
  }
  .reply-text :deep(table:has(th:nth-child(5)) td:first-child) { background: var(--c-bg); }
}
.reply-text :deep(> :first-child) { margin-top: 0; }
.reply-text :deep(> :last-child) { margin-bottom: 0; }

.streaming-cursor .reply-text :deep(> :is(p, h1, h2, h3, h4, h5, h6):last-child::after),
.streaming-cursor .reply-text :deep(> :is(ul, ol):last-child > li:last-child::after) {
  content: '';
  display: inline-block;
  width: 2px;
  height: 1em;
  margin-left: 3px;
  vertical-align: -.1em;
  background: var(--c-primary-500);
  animation: blink 1s ease-in-out infinite alternate;
  animation-play-state: var(--cursor-play-state, running);
}
@keyframes blink { to { opacity: .2; } }
@media (prefers-reduced-motion: reduce) {
  .streaming-cursor { --cursor-play-state: paused; }
}

.reply-photos {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 6px;
  margin: 12px 0 4px;
  max-width: 620px;
  border-radius: 14px;
  overflow: hidden;
}
figure {
  position: relative;
  margin: 0;
  min-width: 0;
  aspect-ratio: 4 / 3;
  background: #e6edf4;
}
.count-1 { grid-template-columns: 1fr; }
.count-1 figure { aspect-ratio: 2 / 1; }
.inline.count-1 { max-width: 460px; margin: 8px 0 20px; }
.inline.count-1 figure { aspect-ratio: 2.5 / 1; }
.count-3 figure:first-child { grid-column: span 2; aspect-ratio: 2.45 / 1; }
.count-3 figure:not(:first-child) { aspect-ratio: 1.65 / 1; }
.reply-photos:not(.count-1, .count-2, .count-3) figure { aspect-ratio: 1.85 / 1; }
.reply-photos:is(.count-5, .count-7) figure:first-child { grid-column: span 2; aspect-ratio: 3 / 1; }
.markdown-body:has(.reply-photos) { container-type: inline-size; }
@container (min-width: 500px) {
  .reply-photos:is(.count-7, .count-8) { grid-template-columns: repeat(4, minmax(0, 1fr)); }
  .reply-photos:is(.count-7, .count-8) figure { aspect-ratio: 1.15 / 1; }
  .reply-photos.count-7 figure:first-child { aspect-ratio: 2.35 / 1; }
}
.photo-toggle {
  display: block;
  width: min(100%, 620px);
  min-height: 38px;
  margin: 6px 0 10px;
  padding: 6px 12px;
  border: 1px solid #dae5fa;
  border-radius: 10px;
  background: #f3f7fe;
  color: #1d56b7;
  cursor: pointer;
  font-family: inherit;
  font-size: 14px;
  font-weight: 600;
}
.photo-toggle:hover { background: #e8f0ff; }
.photo-toggle:focus-visible { outline: 2px solid #225bc2; outline-offset: 2px; }
img { position: absolute; inset: 0; width: 100%; height: 100%; object-fit: cover; }
figcaption {
  position: absolute;
  inset: auto 0 0;
  padding: 30px 10px 8px;
  color: white;
  font-size: 13px;
  font-weight: 600;
  line-height: 1.4;
  text-shadow: 0 1px 3px #02162999;
  background: linear-gradient(transparent, #061d32bf);
  white-space: nowrap;
  overflow: hidden;
  text-overflow: ellipsis;
}
.photo-error { font-size: 13px; color: #586d83; margin: 6px 0 0; }
</style>
