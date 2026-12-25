<template>
  <TransitionGroup tag="ol" name="stop" ref="list" class="timeline" :class="{ sorting: drag, settling }"
    aria-label="景点顺序">
    <li v-for="(stop, i) in stops" :key="stop.id" :class="{ lifted: drag?.index === i }">
      <span aria-hidden="true" class="number">{{ i + 1 }}</span>
      <div class="stop-card" :style="offset(i)">
        <div class="picture" :class="placeholder(stop.id)">
          <img v-if="stop.image" :src="stop.image" :key="stop.image" alt="" draggable="false"
            @error="$event.target.hidden = true" />
        </div>
        <div class="stop-info">
          <div class="stop-heading">
            <h3>{{ stop.name }}</h3>
            <span v-if="mustVisit.includes(stop.name)" class="required">必去</span>
          </div>
          <div v-if="lockedIds.includes(stop.id)" class="locked">
            <el-icon><Lock /></el-icon>已锁定 · {{ stop.minutes }} 分钟
          </div>
          <div v-else class="stepper" :class="{ invalid: !validMinutes(stop.minutes) }">
            <button :disabled="stop.minutes <= 1" :aria-label="stop.name + '减少停留时间'" title="减少 15 分钟"
              @click="step(i, -15)"><el-icon><Minus /></el-icon></button>
            <label>
              <input type="number" inputmode="numeric" min="1" max="720" :aria-label="stop.name + '停留分钟数'"
                :value="stop.minutes" :aria-invalid="!validMinutes(stop.minutes)"
                @focus="$event.target.select()" @blur="$emit('endInput')" @keydown.enter="$event.target.blur()"
                @input="$emit('resize', i, $event.target.value === '' ? '' : $event.target.valueAsNumber, true)" />
              分钟
            </label>
            <button :disabled="stop.minutes >= 720" :aria-label="stop.name + '增加停留时间'" title="增加 15 分钟"
              @click="step(i, 15)"><el-icon><Plus /></el-icon></button>
          </div>
        </div>
        <template v-if="!lockedIds.includes(stop.id)">
          <div class="actions">
            <button class="more" :aria-label="stop.name + '更多操作'" title="移动或移除" @click="$emit('tools', i)">
              <el-icon><MoreFilled /></el-icon>
            </button>
            <button class="swap" :aria-label="'替换' + stop.name" @click="$emit('replace', i)">
              <el-icon><Refresh /></el-icon>替换
            </button>
          </div>
          <button class="grip" :aria-label="'调整' + stop.name + '顺序'" title="拖动排序，或点按调整"
            @pointerdown="startDrag($event, i)" @pointermove="moveDrag" @pointerup="finishDrag"
            @pointercancel="cancelDrag" @lostpointercapture="cancelDrag"
            @keydown.up.prevent="reorder(i, i - 1)" @keydown.down.prevent="reorder(i, i + 1)"
            @click="!$event.detail && $emit('tools', i)">
            <svg width="16" height="24" viewBox="0 0 16 24" fill="currentColor" aria-hidden="true">
              <circle v-for="n in 6" :key="n" :cx="n % 2 ? 4.5 : 11.5" :cy="5 + Math.floor((n - 1) / 2) * 7" r="1.7" />
            </svg>
          </button>
        </template>
      </div>
    </li>
  </TransitionGroup>
</template>

<script setup>
import { nextTick, onBeforeUnmount, ref, shallowRef } from 'vue'
import { Lock, Minus, MoreFilled, Plus, Refresh } from '@element-plus/icons-vue'
import { validMinutes } from '@/utils/routeDraft'

const props = defineProps({ stops: Array, lockedIds: Array, mustVisit: Array, active: Number })
const emit = defineEmits(['resize', 'endInput', 'move', 'tools', 'replace', 'hoverDay'])
// 图片缺失时按景点标识选择插画，排序时插画跟随景点。
const placeholder = id => 'scene-' + (String(id).slice(-1).charCodeAt(0) % 3)
function step(i, amount) {
  emit('resize', i, Math.min(720, Math.max(1, Number(props.stops[i].minutes) + amount)))
}
function reorder(i, target) {
  if (target >= 0 && target < props.stops.length) emit('move', i, props.active, target)
}

// 按下手柄后只改变卡片的视觉位置。松手时一次性提交，轻触仍然能打开操作面板。
const list = ref()
const drag = shallowRef()
const settling = ref(false)
let pointer
let didDrag = false
let frame
function startDrag(e, index) {
  if (!e.isPrimary || e.button !== 0) return
  didDrag = false
  const el = list.value.$el
  const scroller = el.closest('.route-scroll')
  const rects = [...el.children].filter(row => !row.classList.contains('stop-leave-active'))
    .map(row => row.getBoundingClientRect())
  const bounds = scroller.getBoundingClientRect()
  pointer = { id: e.pointerId, index, start: e.clientY, x: e.clientX, y: e.clientY, rects,
    scroller, top: scroller.scrollTop, maxScroll: scroller.scrollHeight - scroller.clientHeight,
    topEdge: bounds.top + scroller.querySelector('.route-summary').offsetHeight, bottomEdge: bounds.bottom }
  e.currentTarget.setPointerCapture(e.pointerId)
}
function moveDrag(e) {
  if (!pointer || e.pointerId !== pointer.id) return
  pointer.x = e.clientX
  pointer.y = e.clientY
  if (!didDrag && Math.abs(e.clientY - pointer.start) < 5) return
  didDrag = true
  if (!frame) frame = requestAnimationFrame(paintDrag)
}
function paintDrag() {
  frame = null
  const { index, start, x, y, rects, scroller, top, maxScroll, topEdge, bottomEdge } = pointer
  const over = document.elementFromPoint(x, y)?.closest('[data-route-day]')
  const day = over ? Number(over.dataset.routeDay) : props.active
  if (day !== drag.value?.day) emit('hoverDay', day === props.active ? null : day)
  const speed = y < topEdge + 42 ? -8 : y > bottomEdge - 42 ? 8 : 0
  const scrollTop = scroller.scrollTop
  if (speed && !over) scroller.scrollTop = Math.min(maxScroll, scrollTop + speed)
  const delta = y - start + scroller.scrollTop - top
  const center = rects[index].top + rects[index].height / 2 + delta
  const distance = r => Math.abs(center - (r.top + r.height / 2))
  const position = rects.reduce((best, r, i) => distance(r) < distance(rects[best]) ? i : best, index)
  drag.value = { index, position, delta, day, height: rects[index].height }
  if (scrollTop !== scroller.scrollTop) frame = requestAnimationFrame(paintDrag)
}
function offset(i) {
  if (!drag.value) return
  const { index, position, delta, height, day } = drag.value
  if (i === index) return { transform: 'translateY(' + delta + 'px) scale(1.015)' }
  if (day !== props.active) return
  if (i > index && i <= position) return { transform: 'translateY(-' + height + 'px)' }
  if (i < index && i >= position) return { transform: 'translateY(' + height + 'px)' }
}
function cancelDrag() {
  cancelAnimationFrame(frame)
  frame = null
  pointer = null
  if (drag.value) emit('hoverDay', null)
  drag.value = null
}
function finishDrag(e) {
  if (!pointer || e.pointerId !== pointer.id) return
  if (!didDrag) {
    emit('tools', pointer.index)
  } else {
    cancelAnimationFrame(frame)
    pointer.y = e.clientY
    pointer.x = e.clientX
    paintDrag()
    const { index, day, position } = drag.value
    // 拖动时已为相邻卡片让位，落下时不再从旧位置重复播放一次位移动画。
    settling.value = true
    nextTick(() => { settling.value = false })
    if (day !== props.active) emit('move', index, day)
    else reorder(index, position)
  }
  cancelDrag()
}
onBeforeUnmount(cancelDrag)
defineExpose({ cancelDrag, dragging: () => !!pointer })
</script>

<style scoped>
.timeline { list-style: none; padding: 0; margin: 0; position: relative; }
li { position: relative; padding: 0 0 14px 40px; }
li:not(:last-child)::before {
  content: ""; position: absolute; left: 13px; top: 36px; bottom: -17px;
  border-left: 2px dashed #c6d6ee;
}
.number {
  position: absolute; left: 0; top: 21px; display: grid; place-items: center;
  width: 28px; height: 28px; border-radius: 50%; color: #fff; background: var(--route-blue);
  font: 700 15px var(--font-num); box-shadow: 0 0 0 4px var(--route-bg), 0 4px 9px #1856bd26;
}
.stop-card {
  display: flex; align-items: center; min-height: 106px; padding: 12px 4px 12px 13px; gap: 14px;
  border: 1px solid #e2e9f4; border-radius: 18px; background: white;
  box-shadow: 0 3px 10px #24497806, 0 1px 2px #24497805;
  transition: border-color .2s, box-shadow .2s;
}
.stop-card:hover, .stop-card:focus-within { border-color: #b7cef5; box-shadow: 0 5px 17px #2255a40d; }
.picture { flex: none; width: 82px; height: 80px; border-radius: 12px; background: #e1effa center / cover; overflow: hidden; }
.scene-0 { background-image: url('../assets/guide-lake.svg'); }
.scene-1 { background-image: url('../assets/guide-peaks.svg'); }
.scene-2 { background-image: url('../assets/guide-panorama.svg'); }
.picture img { width: 100%; height: 100%; object-fit: cover; transition: transform .45s var(--ease-out); }
.stop-info { flex: 1; min-width: 0; }
.stop-heading, .locked, .stepper, .stepper label { display: flex; align-items: center; }
.stop-heading { gap: 6px; flex-wrap: wrap; margin: 2px 0 9px; }
h3 { font-size: 17px; margin: 0; line-height: 1.4; }
.required { color: #a55009; background: #fff0d5; padding: 1px 7px; border-radius: 6px; font-size: 12px; font-weight: 600; }
.locked { color: #546a83; gap: 5px; font-size: 13px; }
.stepper { width: fit-content; border-radius: 10px; background: #f2f6fc; color: #516a86; }
.stepper:focus-within { box-shadow: 0 0 0 2px #769efd; }
.stepper.invalid { box-shadow: 0 0 0 2px #df623e; }
.stepper label { font-size: 12px; gap: 2px; padding-right: 5px; }
input {
  padding: 0; width: 36px; height: 34px; text-align: center; background: transparent;
  color: #173454; border: 0; font: 650 16px var(--font-num); appearance: textfield; outline: none;
}
input::-webkit-inner-spin-button, input::-webkit-outer-spin-button { appearance: none; }
.stepper button { width: 35px; height: 35px; color: var(--route-blue); }
.actions { display: flex; flex-direction: column; align-items: flex-end; align-self: stretch; justify-content: space-between; }
.more { color: #627893; font-size: 18px; width: 38px; height: 32px; }
.swap { font-size: 13px; height: 35px; padding: 0 8px; color: var(--route-blue); }
.grip { touch-action: none; color: #9bacc1; width: 36px; align-self: stretch; cursor: grab; margin-left: -10px; }
.grip svg { pointer-events: none; }
.sorting { user-select: none; cursor: grabbing; }
.sorting .stop-card { transition: transform .22s var(--ease-out); }
.sorting .lifted { z-index: 2; }
.sorting .lifted .stop-card {
  transition: none; border-color: #75a2ff; box-shadow: 0 13px 30px #184dac2e;
  pointer-events: none; opacity: .96;
}
.sorting .number { opacity: .65; }
.stop-enter-active, .stop-leave-active { transition: opacity .18s, transform .28s var(--ease-out); }
.stop-enter-from, .stop-leave-to { opacity: 0; transform: translateY(8px) scale(.97); }
.stop-leave-active { position: absolute; width: 100%; pointer-events: none; }
.timeline:not(.sorting, .settling) .stop-move { transition: transform .3s var(--ease-out); }
@media (hover:hover) {
  .stop-card:hover img { transform: scale(1.06); }
}
@media (max-width: 540px) {
  li { padding-left: 30px; padding-bottom: 12px; }
  .number { width: 22px; height: 22px; font-size: 13px; top: 18px; }
  li:not(:last-child)::before { left: 10px; }
  .stop-card { gap: 8px; min-height: 98px; padding: 9px 0 9px 9px; border-radius: 15px; }
  .picture { width: 56px; height: 68px; border-radius: 10px; }
  h3 { font-size: 15px; }
  .stepper button { width: 32px; height: 36px; }
  .swap { padding: 0 4px; }
  .grip { margin-left: -7px; width: 32px; }
  .stop-heading { margin-bottom: 7px; gap: 4px; }
}
@media (max-width: 375px) {
  .picture { display: none; }
}
</style>
