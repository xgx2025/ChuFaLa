<template>
  <div ref="box" tabindex="0" role="region">{{ visible }}</div>
</template>

<script setup lang="ts">
import { ref, watch, onBeforeUpdate, onUpdated } from 'vue'

const props = defineProps<{ text: string, reveal: boolean }>()
const visible = ref('')
const box = ref<HTMLElement>()
let follow = true

// 同一帧可能到达多个完整快照。只平滑展示已收到的字，不阻塞正文或改变步骤状态。
watch(() => [props.text, props.reveal] as const, ([text, reveal], _, onCleanup) => {
  if (!reveal || !text.startsWith(visible.value) || window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
    visible.value = text
    return
  }
  const chars = Array.from(text)
  const from = Array.from(visible.value).length
  const count = chars.length - from
  if (!count) return
  const duration = Math.min(950, count * 25)
  const start = performance.now()
  let frame: number
  function draw(now: number) {
    const next = from + Math.max(1, Math.ceil(count * (now - start) / duration))
    visible.value = chars.slice(0, next).join('')
    if (next < chars.length) frame = requestAnimationFrame(draw)
  }
  draw(start)
  onCleanup(() => cancelAnimationFrame(frame))
}, { immediate: true })

// 用户向上翻阅时保留阅读位置。
onBeforeUpdate(() => {
  const el = box.value
  follow = !!el && el.scrollHeight - el.scrollTop - el.clientHeight < 4
})
onUpdated(() => {
  if (follow && props.reveal && box.value) box.value.scrollTop = box.value.scrollHeight
})
</script>
