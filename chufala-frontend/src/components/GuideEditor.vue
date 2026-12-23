<template>
  <section class="editor" ref="editor">
    <header>
      <strong>{{ plan.destination }} · 基于第 {{ plan.version }} 版</strong>
      <p>只编辑景点和停留时间。按原条件复核全程，保留住宿和订单。</p>
      <p v-if="plan.planning.constraints?.mustVisit?.length">必去 {{ plan.planning.constraints.mustVisit.join('、') }}</p>
      <p v-if="loading" role="status">正在读取候选…</p>
      <button v-else-if="optionError" @click="loadOptions">重试读取同城候选</button>
    </header>
    <div v-if="preview">
      <h3>核对新安排</h3>
      <BudgetDetails :summary="preview.plan.budgetSummary" :limit="plan.budget" />
      <div v-for="(day, index) in preview.plan.dailySchedules" :key="day.day" class="day">
        <strong>第 {{ day.day }} 天</strong>
        <p>原安排 · {{ plan.dailySchedules[index].activities.map(s => s.name + ' ' + s.visit.start + '–' + s.visit.end).join('、') }}</p>
        <div v-for="s in day.activities" :key="s.id" class="row">
          <b>{{ s.visit.start }}–{{ s.visit.end }}　{{ s.name }}</b>
          <small v-if="s.visit.transitMinutes">{{ s.distance }} · 约 {{ s.visit.transitMinutes }} 分钟 · 休息 {{ s.visit.restMinutes }} 分钟</small>
        </div>
      </div>
    </div>
    <fieldset v-else :disabled="busy">
      <details v-if="!changed">
        <summary>选定范围咨询顾问</summary>
        <p>按已保存的时间表选择一站或多天。顾问提供建议，实际修改需另行复核保存。</p>
        <section v-for="day in plan.dailySchedules" :key="day.day">
          <b>第 {{ day.day }} 天</b>
          <button v-for="period in ['上午','下午','全天']" :key="period" @click="choose(day,period)">{{ period }}</button>
          <label v-for="s in day.activities" :key="s.id">
            <input type="checkbox" v-model="scope" :value="s.id" />{{ s.visit.start }}　{{ s.name }}
          </label>
        </section>
        <button :disabled="!scope.length" @click="$emit('consult', description)">向顾问提问</button>
      </details>
      <label v-if="sources.length">按日组合
        <select v-model="source" @change="readSource">
          <option value="">选择同城行程</option>
          <option v-for="s in sources" :key="s.id" :value="String(s.id)">{{ s.startDate }} · {{ s.dayNum }} 天 · {{ s.people }} 人 · ¥{{ s.budget }}</option>
        </select>
      </label>
      <label v-if="imported">取用哪一天的景点
        <select v-model="sourceDay">
          <option v-for="(d,i) in imported" :key="d.day" :value="i">第 {{ d.day }} 天 · {{ d.activities?.map(s => s.name).join('、') }}</option>
        </select>
      </label>
      <div v-for="(day, i) in days" :key="i" class="day" :ref="el => sections[i] = el"
        @dragover.prevent @drop.prevent="drop(i, day.length)">
        <strong>第 {{ i + 1 }} 天</strong>
        <button v-if="imported" @click="copyDay(i)">替换本日景点</button>
        <div v-for="(stop,j) in day" :key="stop.id" class="row" :draggable="!locked(stop)"
          @dragstart="dragged = [i,j]" @dragend="dragged = null" @drop.stop.prevent="drop(i, j)">
          <b>{{ j+1 }}　{{ stop.name }} {{ locked(stop) ? '· 已锁定' : '' }}</b>
          <template v-if="!locked(stop)">
            <label>停留 <input v-model.number="stop.minutes" type="number" min="1" max="720" /> 分钟</label>
            <div class="tools">
              <button :disabled="j === 0" @click="move(i,j,i,j-1)">上移</button>
              <button :disabled="j === day.length-1" @click="move(i,j,i,j+1)">下移</button>
              <select v-if="days.length > 1" :value="i" aria-label="移动到其他日期"
                @change="move(i,j,+$event.target.value)">
                <option v-for="(_, k) in days" :key="k" :value="k">{{ k === i ? '移至' : '第 ' + (k+1) + ' 天' }}</option>
              </select>
              <button @click="day.splice(j,1)">移除</button>
            </div>
            <select v-if="available.length" value="" aria-label="替换景点" @change="replace(i,j,$event.target.value)">
              <option value="">换个景点</option>
              <option v-for="s in available" :key="s.id" :value="s.id">{{ s.name }}</option>
            </select>
          </template>
        </div>
        <select v-if="available.length && day.length < 6" value="" aria-label="添加景点"
          @change="replace(i,day.length,$event.target.value)">
          <option value="">添加同城景点</option>
          <option v-for="s in available" :key="s.id" :value="s.id">{{ s.name }}</option>
        </select>
      </div>
    </fieldset>
    <footer>
      <p v-if="error" role="alert">{{ error }}</p>
      <button v-if="conflict" :disabled="busy" @click="$emit('reload')">重新打开最新行程</button>
      <template v-else>
        <button v-if="preview && !uncertain" :disabled="busy" @click="preview = null; error = ''">继续编辑</button>
        <button class="primary" :disabled="busy || (!preview && !changed)" @click="submit">
          {{ busy ? '正在核对' : uncertain ? '重试原操作' : preview ? '确认保存新版' : '复核整份行程' }}
        </button>
      </template>
    </footer>
  </section>
</template>

<script setup>
import { ref, computed, nextTick, onMounted } from 'vue'
import { getEditOptions, previewTripEdit, confirmTripEdit, getHistoricalItineraryService } from '@/api/agent'
import BudgetDetails from './BudgetDetails.vue'

const props = defineProps({ plan: Object, lockedIds: Array, selected: Number, history: Array })
const emit = defineEmits(['saved', 'reload', 'busy', 'consult'])
const scope = ref([])
function choose(day, period) {
  const ids = day.activities.filter(s => period === '全天' ||
    (s.visit.start < '12:00' ? '上午' : '下午') === period).map(s => s.id)
  scope.value = ids.every(id => scope.value.includes(id))
    ? scope.value.filter(id => !ids.includes(id)) : [...new Set([...scope.value, ...ids])]
}
const description = computed(() => props.plan.dailySchedules.flatMap(day =>
  day.activities.filter(s => scope.value.includes(s.id)).map(s => '第' + day.day + '天' + s.name)).join('、'))
const sections = []
const editor = ref()
const simplify = s => ({ id:s.id, name:s.name, minutes:s.visit?.minutes ?? 60 })
const days = ref(props.plan.dailySchedules.map(day => day.activities.map(simplify)))
const original = JSON.stringify(days.value)
const changed = computed(() => JSON.stringify(days.value) !== original)
const options = ref([])
const optionError = ref(false)
const loading = ref(false)
const busy = ref(false)
const error = ref('')
const conflict = ref(false)
const uncertain = ref(false)
const preview = ref()
const source = ref('')
const sourceDay = ref(0)
const imported = ref()
const sources = computed(() => props.history.filter(s =>
  s.destination === props.plan.destination && String(s.id) !== props.plan.planId))
const locked = stop => props.lockedIds.includes(stop.id)
const available = computed(() => {
  const used = new Set(days.value.flat().map(stop => stop.id))
  return options.value.filter(stop => !used.has(stop.id) && !props.plan.planning.constraints?.avoid?.includes(stop.name))
})
let dragged
let edit

async function loadOptions() {
  loading.value = true
  optionError.value = false
  try { options.value = (await getEditOptions(props.plan.planId)).data }
  catch { optionError.value = true }
  finally { loading.value = false }
}
onMounted(() => {
  loadOptions()
  nextTick(() => sections[props.selected]?.scrollIntoView({ block:'nearest', behavior:'instant' }))
})

async function readSource() {
  const id = source.value
  imported.value = null
  sourceDay.value = 0
  error.value = ''
  if (!id) return
  try {
    const { data } = await getHistoricalItineraryService(id)
    if (source.value !== id) return
    if (data?.planId !== id || data.destination !== props.plan.destination || !data.dailySchedules?.length) throw new Error()
    imported.value = data.dailySchedules
  } catch {
    if (source.value === id) {
      source.value = ''
      error.value = '无法读取这份行程，请重新选择'
    }
  }
}
function copyDay(i) {
  if (days.value[i].some(locked)) {
    error.value = '当天有锁定项，不能整天替换'
    return
  }
  error.value = ''
  days.value[i] = (imported.value[sourceDay.value].activities || []).map(simplify)
}
function move(i,j,k,index = days.value[k].length) {
  if (locked(days.value[i][j])) return
  const [stop] = days.value[i].splice(j,1)
  days.value[k].splice(index,0,stop)
}
function drop(index, position) {
  if (dragged) move(...dragged,index,position)
  dragged = null
}
function replace(i,j,id) {
  const option = available.value.find(s => s.id === id)
  if (option) days.value[i].splice(j,1,{...option})
}

async function submit() {
  if (busy.value) return
  error.value = ''
  if (!preview.value && days.value.flat().some(({ minutes }) =>
    !Number.isInteger(minutes) || minutes < 1 || minutes > 720)) {
    error.value = '停留时间须为 1 至 720 的整数分钟'
    return
  }
  busy.value = true
  emit('busy', true)
  const id = props.plan.planId
  try {
    if (preview.value) {
      const { requestId, fingerprint } = preview.value
      const { data } = await confirmTripEdit(id, edit, requestId, fingerprint)
      if (data?.planId !== id || data.version <= edit.baseVersion) throw new Error()
      emit('saved', data)
    } else {
      edit = { baseVersion:props.plan.version, lockedIds:[...props.lockedIds],
        days:days.value.map(day => day.map(({id, minutes}) => ({id, minutes}))) }
      const { data } = await previewTripEdit(id, edit)
      if (data?.plan?.planId !== id || !data.requestId || !data.fingerprint) throw new Error()
      preview.value = data
      nextTick(() => editor.value?.closest('.el-drawer__body')?.scrollTo(0, 0))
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
    emit('busy', false)
  }
}
</script>

<style scoped>
.editor { font-size: 14px; color: #193452; overflow-wrap: anywhere; }
header > strong { font-size: 17px; }
p { margin: 8px 0; color: #526981; }
fieldset { min-width: 0; border: none; padding: 0; margin: 0; }
.day { margin-top: 18px; border-top: 1px solid #e0e7f0; padding-top: 14px; }
.day > strong { font-size: 17px; margin-right: 10px; }
.row { margin: 10px 0; background: #f5f8fc; border-radius: 14px; padding: 14px; }
.row[draggable=true] { cursor: grab; }
b, small, label { display: block; margin: 5px 0; }
small { color: #576c85; }
button, select, input {
  font: inherit;
  min-height: 44px;
  border: 1px solid #dce5f1;
  background: white;
  color: #28466c;
  padding: 5px 10px;
  border-radius: 10px;
  max-width: 100%;
}
button, select { cursor: pointer; }
button:enabled:hover, select:hover { border-color: #7fa8ed; }
input { width: 76px; }
input[type=number] { font-weight: 600; text-align: center; }
label select, .day > select, .row > select { width: 100%; margin-top: 6px; }
details { margin: 14px 0; padding: 0 12px; background: #eef5ff; border-radius: 12px; }
details[open] { padding-bottom: 12px; }
details button { margin: 3px; }
summary { padding: 12px 0; color: #1956c8; cursor: pointer; font-weight: 600; }
input[type=checkbox] { width: 18px; min-height: 18px; vertical-align: middle; accent-color: #2563eb; margin-right: 7px; }
.tools { display: flex; gap: 5px; flex-wrap: wrap; margin: 6px 0 0; }
.tools button, .tools select { flex: 1 0 auto; padding-inline: 7px; font-size: 13px; }
.tools button:last-child { color: #a94b37; }
button:disabled { opacity: .5; cursor: not-allowed; }
footer {
  position: sticky;
  bottom: 0;
  display: flex;
  flex-wrap: wrap;
  gap: 8px;
  background: white;
  padding: 14px 0 max(16px, env(safe-area-inset-bottom));
  border-top: 1px solid #e6ebf2;
  margin-top: 12px;
}
footer p { width: 100%; }
footer button { flex: auto; font-weight: 600; }
.primary { background: var(--c-primary-600); color: white; border-color: transparent; }
[role=alert] { color: #943e1f; }
</style>
