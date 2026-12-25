<template>
  <div class="route-editor">
    <div class="editor" :inert="!!panel" @keydown="onShortcut">
      <header class="route-cover">
        <div class="landscape" aria-hidden="true">
          <svg viewBox="0 0 210 72" fill="none">
            <path class="trail" d="M3 65C37 17 116 16 89 46S44 40 79 25Q102 15 141 24"
              stroke="#2d74b3" stroke-width="3" stroke-linecap="round" stroke-dasharray="6 8" />
            <g transform="translate(121 5) rotate(-7 38 30) scale(.92)">
              <g class="plane">
                <path d="M1 23 93 6 55 69 39 40Z" fill="#2678ed"/>
                <path d="M39 40 93 6 55 69Z" fill="#1e50b8"/>
                <path d="M29 35 93 6 39 40 29 58Z" fill="#fff"/>
                <path d="M39 40 45 51 29 58Z" fill="#143e87"/>
              </g>
            </g>
          </svg>
        </div>
        <h2>{{ preview ? '核对新安排' : '编辑路线' }}</h2>
        <p><el-icon><Location /></el-icon>{{ plan.destination }} · {{ days.length === 1 && date(0) ? date(0) : days.length + ' 日行程' }} · 第 {{ plan.version }} 版</p>
        <button class="icon close-editor" :disabled="busy" aria-label="关闭编辑路线" @click="requestClose">
          <el-icon><Close /></el-icon>
        </button>
      </header>

      <nav v-if="!preview && days.length > 1" ref="tabs" aria-label="编辑日期" class="route-days">
        <div class="day-track" :style="{ '--active': active, '--count': days.length }">
          <button v-for="(day, i) in days" :key="i" :data-route-day="i" :aria-current="i === active ? 'date' : undefined"
            :class="{ hovering: hoverDay === i, dirty: dirty[i] }" @click="switchDay(i)">
            第 {{ i + 1 }} 天 <small>{{ date(i) }}</small>
            <span v-if="dirty[i]" class="sr-only">已调整</span>
          </button>
        </div>
      </nav>

      <div ref="scroll" class="route-scroll" :inert="busy || conflict"
        @touchstart.passive="startSwipe" @touchend.passive="endSwipe" @touchcancel="swipe = null">
        <RouteReview v-if="preview" :result="preview.plan" :plan="plan" :dirty="dirty" />
        <template v-else>
          <div class="route-summary">
            <strong>{{ today.length }} 站</strong>
            <span><el-icon><Clock /></el-icon>停留 <span class="duration" :key="duration">{{ duration }}</span></span>
            <button class="icon" :disabled="!canUndo" title="撤销" aria-label="撤销" @click="undo">
              <el-icon><RefreshLeft /></el-icon>
            </button>
            <button class="icon" :disabled="!canRedo" title="重做" aria-label="重做" @click="redo">
              <el-icon><RefreshRight /></el-icon>
            </button>
          </div>
          <section :key="active" class="day-content" :class="{ backward }">
            <RouteTimeline ref="timeline" :stops="today" :active="active" :locked-ids="lockedIds" :must-visit="mustVisit"
              @resize="resize" @end-input="endInput" @move="moveStop" @tools="openPanel('tools', $event)"
              @replace="openPanel('places', $event)" @hover-day="hoverDay = $event" />
            <div v-if="!today.length" class="empty-day">
              <el-icon><MapLocation /></el-icon>
              <strong>从第一站开始安排</strong>
              <span>{{ days.length > 1 ? '可以添加同城景点，或从其他日期移入。' : '添加同城景点，安排游览顺序。' }}</span>
            </div>
            <div class="additions">
              <button v-if="optionError" class="add" @click="loadOptions">读取同城景点失败，重试</button>
              <button v-else class="add" :disabled="loading || today.length >= 6 || !available.length" @click="openPanel('places', today.length)">
                <el-icon v-if="loading" class="is-loading"><Loading /></el-icon>
                <el-icon v-else-if="today.length < 6 && available.length"><Plus /></el-icon>
                {{ loading ? '正在读取景点' : today.length >= 6 ? '当天已满 6 站' : available.length ? '添加景点' : '暂无其他同城景点' }}
              </button>
              <button v-if="sources.length" class="combine" @click="openPanel('import')"><el-icon><CopyDocument /></el-icon>按日组合</button>
            </div>
            <p class="tip" v-if="today.some(s => !locked(s))">拖动右侧手柄排序，点按可{{ days.length > 1 ? '跨天移动或' : '' }}移除景点</p>
            <p class="tip" v-else-if="today.length">可在旅行手册中解除景点锁定</p>
          </section>
        </template>
      </div>

      <footer>
        <p v-if="error" role="alert">{{ error }}</p>
        <p v-else-if="problem" role="alert">
          {{ problem.message }}
          <button v-if="problem.index != null && problem.index !== active" @click="switchDay(problem.index)">前往调整</button>
        </p>
        <p v-else-if="moved && !preview" role="status">
          <span>{{ moved.name }} 已移至第 {{ moved.day + 1 }} 天</span>
          <button @click="switchDay(moved.day)">查看</button>
        </p>
        <p v-else class="footnote" role="status">
          <el-icon><CircleCheck /></el-icon>
          {{ preview ? '确认后保存为新版本，原版仍可查看' : changed ? '已调整 ' + dirty.filter(Boolean).length + ' 天，复核后再保存' : '先复核再保存，住宿和订单保持不变' }}
        </p>
        <div class="submit-row">
          <button v-if="conflict" class="primary" @click="$emit('reload')">重新打开最新行程</button>
          <template v-else>
            <button v-if="preview && !uncertain" class="secondary" :disabled="busy" @click="backToDraft">继续编辑</button>
            <button v-else-if="!preview && changed" class="secondary" :disabled="busy" @click="openPanel('reset')">还原路线</button>
            <button v-else-if="!preview" class="secondary" @click="openPanel('consult')"><el-icon><ChatDotRound /></el-icon>咨询顾问</button>
            <button class="primary" :disabled="busy || (!preview && (!changed || !!problem))" @click="submit">
              <el-icon v-if="busy" class="is-loading"><Loading /></el-icon>
              {{ busy ? (preview ? '正在保存' : '正在复核') : uncertain ? '重试原操作' : preview ? '确认保存新版' : '复核整份行程' }}
            </button>
          </template>
        </div>
      </footer>
    </div>
    <Transition name="sheet">
      <RouteSheet v-if="panel" :panel="panel" :index="index" :plan="plan" :days="days" :active="active"
        :available="available" :option-error="optionError" :loading="loading" :sources="sources" v-model:import-error="importError"
        :uncertain="uncertain" @close="closePanel" @retry="loadOptions" @select="selectStop" @remove="selectStop()"
        @move="moveStop" @copy="copyDay" @consult="$emit('consult', $event)" @confirm="confirmAction" />
    </Transition>
  </div>
</template>

<script setup>
import { ref, computed, nextTick, onMounted, watch } from 'vue'
import dayjs from 'dayjs'
import { ChatDotRound, CircleCheck, Clock, Close, CopyDocument, Loading, Location, MapLocation, Plus, RefreshLeft, RefreshRight } from '@element-plus/icons-vue'
import { getEditOptions, previewTripEdit, confirmTripEdit } from '@/api/agent'
import { stayTime, useRouteDraft, validMinutes } from '@/utils/routeDraft'
import RouteTimeline from './RouteTimeline.vue'
import RouteReview from './RouteReview.vue'
import RouteSheet from './RouteSheet.vue'

const props = defineProps({ plan: Object, lockedIds: Array, selected: Number, history: Array })
const emit = defineEmits(['saved', 'reload', 'close', 'consult'])
// 用打开编辑器时的快照复核，期间若行程有新版，交由服务端按原版本检测冲突。
const plan = props.plan
const lockedIds = [...props.lockedIds]
const { active, days, today, dirty, changed, locked, resize, move, changeStop, importDay,
  endInput, canUndo, canRedo, undo, redo, reset } = useRouteDraft(plan.dailySchedules, props.selected, lockedIds)
const tabs = ref()
const timeline = ref()
const scroll = ref()
const backward = ref(false)
const hoverDay = ref(null)
const moved = ref()
watch([active, days], () => { moved.value = null }, { flush: 'sync' })
const date = i => plan.startDate ? dayjs(plan.startDate).add(i, 'day').format('MM.DD') : ''
const sources = computed(() => props.history.filter(s =>
  s.destination === plan.destination && String(s.id) !== plan.planId))
const duration = computed(() => stayTime(today.value))
const mustVisit = plan.planning.constraints.mustVisit ?? []
const avoid = plan.planning.constraints.avoid ?? []
const options = ref([])
const optionError = ref(false)
const loading = ref(false)
const available = computed(() => {
  const used = new Set(days.value.flat().map(stop => stop.id))
  return options.value.filter(stop => !used.has(stop.id) && !avoid.includes(stop.name))
})
const problem = computed(() => {
  if (!changed.value) return
  for (const [index, day] of days.value.entries()) {
    if (!day.length) return { index, message: '第 ' + (index + 1) + ' 天至少需要一站' }
    if (day.some(s => !validMinutes(s.minutes))) return { index, message: '第 ' + (index + 1) + ' 天的停留时间须为 1 至 720 的整数分钟' }
  }
  const missing = mustVisit.find(name => !days.value.some(day => day.some(s => s.name === name)))
  if (missing) return { message: '请保留必去景点「' + missing + '」' }
})
async function loadOptions() {
  loading.value = true
  optionError.value = false
  try {
    const { data } = await getEditOptions(plan.planId)
    if (!Array.isArray(data)) throw new Error()
    options.value = data
  } catch { optionError.value = true }
  finally { loading.value = false }
}
function alignDay(smooth = false) {
  const strip = tabs.value
  const tab = strip?.querySelector('[aria-current]')
  if (!tab) return
  const reduce = window.matchMedia('(prefers-reduced-motion: reduce)').matches
  const offset = tab.getBoundingClientRect().left - strip.getBoundingClientRect().left
  strip.scrollTo({ left: strip.scrollLeft + offset - (strip.clientWidth - tab.offsetWidth) / 2,
    behavior: smooth && !reduce ? 'smooth' : 'instant' })
}
// 抽屉挂载时宽度可能仍是零。等日期栏实际可见后再对齐，横竖屏切换也保持选中日期可见。
watch(tabs, (strip, _, onCleanup) => {
  if (!strip) return
  const observer = new ResizeObserver(() => alignDay())
  observer.observe(strip)
  onCleanup(() => observer.disconnect())
})
function switchDay(i) {
  if (busy.value || i < 0 || i >= days.value.length || timeline.value?.dragging()) return
  active.value = i
}
let swipe
function startSwipe(e) {
  const point = e.touches[0]
  swipe = !preview.value && days.value.length > 1 && e.touches.length === 1
    && point.clientX > 24 && point.clientX < window.innerWidth - 24
    && !e.target.closest('input, button, label') ? point : null
}
function endSwipe(e) {
  if (!swipe) return
  const dx = e.changedTouches[0].clientX - swipe.clientX
  const dy = e.changedTouches[0].clientY - swipe.clientY
  swipe = null
  if (Math.abs(dx) > Math.max(60, Math.abs(dy) * 2)) switchDay(active.value + (dx < 0 ? 1 : -1))
}
watch(active, (i, previous) => {
  backward.value = i < previous
  scroll.value.scrollTop = 0
  nextTick(() => alignDay(true))
})
onMounted(loadOptions)

const panel = ref('')
const index = ref(0)
const importError = ref('')
let lastFocus
function openPanel(name, i = 0) {
  lastFocus = document.activeElement
  index.value = i
  importError.value = ''
  panel.value = name
}
function closePanel() {
  panel.value = ''
  nextTick(() => lastFocus?.focus({ preventScroll: true }))
}
function requestClose() {
  if (busy.value) return
  if (timeline.value?.dragging()) return timeline.value.cancelDrag()
  if (panel.value) return closePanel()
  if (changed.value && !conflict.value) return openPanel('leave')
  emit('close')
}
defineExpose({ requestClose })
function confirmAction() {
  if (panel.value === 'leave') return emit('close')
  reset()
  closePanel()
}
function selectStop(stop) {
  const adding = index.value === today.value.length
  changeStop(index.value, stop)
  closePanel()
  if (adding) nextTick(() => scroll.value.scrollTo({ top: scroll.value.scrollHeight, behavior: 'instant' }))
}
function moveStop(i, day, position) {
  if (panel.value) closePanel()
  if (day !== active.value && days.value[day].length >= 6) {
    error.value = '第 ' + (day + 1) + ' 天已满 6 站'
    return
  }
  const name = today.value[i].name
  move(i, day, position)
  if (day !== active.value) moved.value = { name, day }
}
function copyDay(activities) {
  importError.value = importDay(activities)
  if (!importError.value) closePanel()
}
function onShortcut(e) {
  if (busy.value || preview.value || conflict.value || timeline.value?.dragging() || e.target.tagName === 'INPUT') return
  if ((e.ctrlKey || e.metaKey) && e.key.toLowerCase() === 'z') {
    e.preventDefault()
    if (e.shiftKey) redo()
    else undo()
  }
}

const busy = ref(false)
const error = ref('')
const conflict = ref(false)
const uncertain = ref(false)
const preview = ref()
let edit
watch(days, () => { error.value = '' })
function backToDraft() {
  preview.value = null
  error.value = ''
}
watch(preview, () => { scroll.value.scrollTop = 0 })
async function submit() {
  if (busy.value || problem.value || conflict.value || !changed.value) return
  error.value = ''
  busy.value = true
  const id = plan.planId
  try {
    if (preview.value) {
      const { requestId, fingerprint } = preview.value
      const { data } = await confirmTripEdit(id, edit, requestId, fingerprint)
      if (data?.planId !== id || !Number.isInteger(data.version) || data.version <= edit.baseVersion) throw new Error()
      emit('saved', data, active.value)
    } else {
      edit = { baseVersion: plan.version, lockedIds,
        days:days.value.map(day => day.map(({id, minutes}) => ({id, minutes}))) }
      const { data } = await previewTripEdit(id, edit)
      if (data?.plan?.planId !== id || !data.requestId || !data.fingerprint) throw new Error()
      preview.value = data
    }
  } catch (e) {
    const status = e.response?.status
    conflict.value = status === 409 || status === 404
    uncertain.value = !!preview.value && !conflict.value && status !== 400
    error.value = uncertain.value ? '未收到保存结果，请重试原操作。'
      : e.response?.data?.message || '暂时无法复核，请检查安排后重试'
    if (status === 400) preview.value = null
  } finally {
    busy.value = false
  }
}
</script>

<style>
.route-editor {
  --route-blue: #245fe4;
  --route-bg: #f4f7fc;
  --route-pad: 26px;
  position: relative; height: 100%; font-size: 14px; color: var(--journal-ink); background: var(--route-bg);
}
:where(.route-editor button) {
  display: inline-flex; align-items: center; justify-content: center; gap: 5px;
  border: 0; border-radius: 10px; padding: 0; color: inherit; font: 550 14px/1.4 var(--font-sans);
  background: transparent; cursor: pointer;
  transition: background .18s, color .18s, box-shadow .2s, scale .18s var(--ease-out);
}
:where(.route-editor button) .el-icon { font-size: 17px; }
.route-editor button.icon { width: 38px; height: 38px; color: #425d80; border-radius: 50%; flex-shrink: 0; }
.route-editor button.icon .el-icon { font-size: 20px; }
.route-editor button:disabled { cursor: not-allowed; opacity: .42; }
@media (hover:hover) {
  .route-editor button:enabled:hover { background-color: #e6efff; color: #154fcd; }
}
.route-editor button:enabled:active { scale: .96; }
.route-editor .primary, .route-editor .secondary { padding: 0 18px; min-height: 48px; border-radius: 14px; font-size: 15px; font-weight: 650; }
.route-editor .secondary { color: #254674; background: #f1f5fc; }
.route-editor button.primary {
  background: var(--route-blue); color: white;
  box-shadow: 0 5px 12px #3068ec2b, inset 0 1px 0 #ffffff26;
}
.route-editor button.primary:disabled { background: #dbe7ff; color: #546e9e; box-shadow: none; opacity: 1; }
.route-editor button.primary:enabled:hover { background: #104fd5; color: white; box-shadow: 0 6px 16px #205cde33; }
.route-editor [role=alert] { color: #ab4127; }
@media(max-width: 540px) {
  .route-editor { --route-pad: 15px; }
  .route-editor .secondary, .route-editor .primary { padding: 0 12px; font-size: 14px; }
}
</style>

<style scoped>
.editor { height: 100%; display: flex; flex-direction: column; }
.route-cover {
  position: relative; isolation: isolate; overflow: hidden; flex: none;
  background: linear-gradient(110deg, #f5faff, #d1e9ff); padding: 24px var(--route-pad) 22px;
}
.landscape {
  position: absolute; z-index: -1; inset: 0 0 0 auto; width: min(52%, 236px);
  background: url('../assets/guide-route.svg') right center / 100% 100% no-repeat;
  mask-image: linear-gradient(90deg, transparent, black 24%);
}
.landscape svg { position: absolute; width: 44%; right: max(25%, 54px); top: 5%; }
.trail { animation: flight .85s ease-out both; }
.plane { animation: glide .8s .12s var(--ease-out) both; }
h2 { font-size: 26px; letter-spacing: .02em; margin: 0 0 5px; line-height: 1.35; }
.route-cover p { display: flex; align-items: center; margin: 0; gap: 4px; color: #496683; width: fit-content; max-width: 58%; }
.close-editor { position: absolute; top: 17px; right: 19px; background: #ffffffe6; box-shadow: 0 2px 9px #16366e0d; }
.route-days {
  overflow-x: auto; flex: none; scrollbar-width: none; background: white; padding: 13px var(--route-pad);
  border-bottom: 1px solid #e3ebf7; overscroll-behavior-x: contain;
}
.day-track {
  position: relative; display: grid; grid-template-columns: repeat(var(--count), 1fr);
  min-width: calc(var(--count) * var(--tab-min, 116px));
}
.day-track::before {
  content: ""; position: absolute; inset: 0; grid-column: 1 / 2; border-radius: 12px;
  background: var(--route-blue); box-shadow: 0 4px 10px #2560d626;
  transform: translateX(calc(var(--active) * 100%)); transition: transform .32s cubic-bezier(.22,.9,.3,1);
}
.route-days button { position: relative; gap: 8px; height: 46px; border-radius: 12px; color: #455e7e; }
.route-days button[aria-current], .route-days button[aria-current]:hover { color: #fff; background: transparent; }
.route-days small { font: 500 13px var(--font-num); opacity: .86; }
.dirty::after {
  content: ""; position: absolute; top: 6px; right: 9px; width: 6px; height: 6px;
  border-radius: 50%; background: #faad34; box-shadow: 0 0 0 2px #fff9;
}
.route-days .hovering { box-shadow: inset 0 0 0 2px var(--route-blue); background: #e8f1ff; }
.route-scroll { flex: 1; min-height: 0; overflow: auto; overscroll-behavior: contain; scrollbar-width: thin; }
.route-summary {
  display: flex; align-items: center; gap: 4px; padding: 14px var(--route-pad) 12px;
  position: sticky; top: 0; z-index: 1; background: var(--route-bg);
}
.route-summary strong { font-size: 18px; margin-right: 10px; white-space: nowrap; }
.route-summary > span { margin-right: auto; display: inline-flex; align-items: center; gap: 5px; font-size: 13px; color: #526c88; }
.duration { animation: tick .22s var(--ease-out); }
.route-summary span .el-icon { font-size: 16px; }
.route-summary button { background: white; border: 1px solid #dae4f3; }
.day-content, .review { animation: reveal-day .32s var(--ease-out); }
.day-content { padding: 0 var(--route-pad) 20px; }
.backward { --shift: -20px; }
.empty-day { display: grid; justify-items: center; gap: 7px; padding: 32px 0; color: #5b6e86; }
.empty-day .el-icon { font-size: 36px; color: #4780ed; background: #e4eeff; width: 72px; height: 72px; border-radius: 50%; }
.empty-day strong { margin-top: 8px; color: var(--journal-ink); font-size: 18px; }
.empty-day + .additions { margin-left: 0; }
.additions { display: flex; gap: 12px; margin-left: 40px; }
.additions button { min-height: 46px; color: var(--route-blue); border-radius: 13px; }
.add { flex: 1; border: 1px dashed #99b7eb; background: #edf4ff; }
.combine { color: #456285; background: white; border: 1px solid #dbe5f3; padding: 0 16px; }
.tip { font-size: 12px; color: #697e97; margin: 15px 0 0 40px; text-align: center; }
footer {
  padding: 12px var(--route-pad) max(20px, env(safe-area-inset-bottom)); background: white; flex: none;
  border-top: 1px solid #e5ebf4; box-shadow: 0 -6px 20px #284c8505;
}
footer p {
  margin: 0 0 10px; font-size: 13px; display: flex; align-items: center; gap: 6px;
  color: #576e88; justify-content: center; max-height: 12vh; overflow: auto;
}
footer p .el-icon { color: #168575; font-size: 16px; }
footer p button { flex: none; color: var(--route-blue); }
.submit-row { display: flex; gap: 12px; }
.submit-row .primary { flex: 1; }
.submit-row .secondary { min-width: 32%; }
.sheet-enter-active, .sheet-leave-active { transition: opacity .24s; }
.sheet-enter-active :deep(section), .sheet-leave-active :deep(section) { transition: transform .28s cubic-bezier(.22,.9,.3,1); }
.sheet-enter-from, .sheet-leave-to { opacity: 0; }
.sheet-enter-from :deep(section), .sheet-leave-to :deep(section) { transform: translateY(32px); }
.sheet-leave-active { pointer-events: none; }
@keyframes flight { from { opacity: 0; stroke-dashoffset: 36; } }
@keyframes glide { from { opacity: 0; transform: translate(-80px, 42px); } }
@keyframes tick { from { opacity: .4; transform: translateY(4px); } }
@keyframes reveal-day { from { opacity: 0; transform: translateX(var(--shift, 20px)); } }
@media(max-width: 540px) {
  .route-cover { padding-block: 18px 16px; }
  h2 { font-size: 22px; }
  .route-cover p { font-size: 12px; }
  .landscape { width: min(49%, 190px); }
  .close-editor { top: 12px; right: 12px; }
  .day-track { --tab-min: 90px; }
  .route-days { padding-block: 9px; }
  .route-days button { flex-direction: column; gap: 1px; height: 51px; }
  .route-days small { font-size: 12px; }
  .route-summary { padding-block: 9px; }
  .route-summary strong { font-size: 16px; margin-right: 5px; }
  .additions, .tip { margin-left: 30px; }
  .additions { gap: 8px; }
  .combine { padding-inline: 10px; }
  footer { padding-block: 10px max(14px, env(safe-area-inset-bottom)); }
}
@media(max-height: 550px) {
  .route-cover { padding-block: 8px; }
  .landscape {
    width: 90px; right: 60px;
    mask-image: linear-gradient(90deg, transparent, black 24% 76%, transparent);
  }
  .landscape svg { right: 25%; }
  h2 { font-size: 19px; margin: 0; }
  .route-cover p, .footnote { display: none; }
  .close-editor { top: 2px; }
  .route-days { padding-block: 5px; }
  .route-days button { height: 40px; }
  .route-summary { padding-block: 5px; }
  footer { padding-block: 7px; }
}
</style>
