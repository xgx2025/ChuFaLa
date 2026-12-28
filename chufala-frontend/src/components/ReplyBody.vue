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
import { previewSize } from '@/utils/chatPhotos'
import { placePhotos, type PhotoGroup } from '@/utils/chatPhotoPlacement'

const props = defineProps<{ reply: AssistantReply }>()
const html = computed(() => DOMPurify.sanitize(
  renderChatMarkdown(props.reply.content || '', props.reply.generationStatus === 'GENERATING'),
  {
    ALLOWED_TAGS: ['p', 'br', 'em', 'strong', 's', 'ol', 'li', 'ul', 'blockquote', 'pre', 'code',
      'h1', 'h2', 'h3', 'h4', 'h5', 'h6', 'hr', 'table', 'thead', 'tbody', 'th', 'td', 'tr', 'a'],
    ALLOWED_ATTR: ['href', 'rel', 'target', 'title', 'start'],
  },
))
// 原始地址已在历史和 SSE 的共同边界校验。失败不重试原大图，不请求替代图源。
const thumbnail = '?x-oss-process=image/resize,m_lfit,w_720,h_540/quality,q_80/format,webp'
const failed = reactive(new Set<string>())
const photos = computed(() => props.reply.generationStatus === 'COMPLETED' ? props.reply.photos ?? [] : [])
const body = ref<HTMLElement>()
const expanded = ref(false)
const groups = shallowRef<PhotoGroup[]>([])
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
.markdown-body { min-width: 0; max-width: 100%; overflow-wrap: anywhere; }
.reply-text :deep(> :first-child) { margin-top: 0; }
.reply-text :deep(> :last-child) { margin-bottom: 0; }
.reply-text :deep(table) { display: block; overflow-x: auto; max-width: 100%; }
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
