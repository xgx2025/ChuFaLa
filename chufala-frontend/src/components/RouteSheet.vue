<template>
  <div class="veil" @click.self="$emit('close')">
    <section ref="sheet" role="dialog" aria-modal="true" aria-labelledby="route-action" tabindex="-1">
      <header>
        <h3 id="route-action">{{ title }}</h3>
        <button class="icon" aria-label="关闭面板" @click="$emit('close')"><el-icon><Close /></el-icon></button>
      </header>
      <template v-if="panel === 'places'">
        <label class="search">
          <el-icon><Search /></el-icon>
          <input ref="search" type="search" v-model.trim="query" :placeholder="'搜索' + plan.destination + '的景点'" aria-label="搜索同城景点" />
        </label>
        <div class="sheet-content">
          <p v-if="loading" role="status">正在读取同城景点…</p>
          <button v-else-if="optionError" class="retry" @click="$emit('retry')">读取失败，重新加载</button>
          <p v-else-if="!choices.length" role="status">{{ available.length ? '没有匹配的景点，试试其他关键词' : '暂无其他可选的同城景点' }}</p>
          <button v-for="s in choices" :key="s.id" class="choice" @click="$emit('select', s)">
            <el-icon><Location /></el-icon><b>{{ s.name }}</b><small>{{ s.minutes }} 分钟</small>
            <el-icon><Refresh v-if="stop" /><Plus v-else /></el-icon>
          </button>
        </div>
      </template>
      <div v-else-if="panel === 'tools'" class="sheet-content">
        <div class="tool-grid">
          <button :disabled="index === 0" @click="$emit('move', index, active, index - 1)">
            <el-icon><Top /></el-icon>上移
          </button>
          <button :disabled="index === days[active].length - 1" @click="$emit('move', index, active, index + 1)">
            <el-icon><Bottom /></el-icon>下移
          </button>
          <button class="danger" @click="$emit('remove')"><el-icon><Delete /></el-icon>移除</button>
        </div>
        <template v-if="days.length > 1">
          <h4>移至其他日期</h4>
          <div class="tool-grid">
            <button v-for="(day, k) in days" :key="k" :disabled="active === k || day.length >= 6" @click="$emit('move', index, k)">
              第 {{ k + 1 }} 天 <small>{{ active === k ? '当前' : day.length >= 6 ? '已满' : day.length + ' 站' }}</small>
            </button>
          </div>
        </template>
      </div>
      <template v-else-if="panel === 'consult'">
        <p>从已保存的行程中选一站或多天，让顾问给出调整建议。</p>
        <div class="sheet-content">
          <div v-for="day in plan.dailySchedules" :key="day.day" class="scope">
            <div class="periods">
              <b>第 {{ day.day }} 天</b>
              <button v-for="period in ['上午','下午','全天']" :key="period" :disabled="!periodStops(day, period).length"
                :aria-pressed="selected(day, period)" @click="choose(day, period)">{{ period }}</button>
            </div>
            <label v-for="s in day.activities" :key="s.id">
              <input type="checkbox" v-model="scope" :value="s.id" />{{ s.visit.start }}　{{ s.name }}
            </label>
          </div>
        </div>
        <button class="primary" :disabled="!scope.length" @click="$emit('consult', description)">
          {{ scope.length ? '已选 ' + scope.length + ' 站 · ' : '' }}向顾问提问
        </button>
      </template>
      <template v-else-if="panel === 'import'">
        <p>从同城行程选取一天，替换第 {{ active + 1 }} 天的景点。</p>
        <div v-if="imported.length" class="source">
          <b>{{ source.startDate }} · {{ source.dayNum }} 天</b>
          <button @click="imported = []; source = null">重选行程</button>
        </div>
        <div v-else class="sheet-content">
          <button v-for="s in sources" :key="s.id" class="choice" :aria-pressed="s === source" @click="readSource(s)">
            <el-icon><Calendar /></el-icon><b>{{ s.startDate }} · {{ s.dayNum }} 天</b>
            <small>{{ s.people }} 人 · ¥{{ s.budget }}</small>
          </button>
        </div>
        <div v-if="imported.length" class="sheet-content">
          <button v-for="(day, i) in imported" :key="day.day" class="choice" :aria-pressed="i === sourceDay"
            @click="sourceDay = i">
            <b>第 {{ day.day }} 天</b><span>{{ day.activities?.map(s => s.name).join('、') || '暂无安排' }}</span>
            <el-icon v-if="i === sourceDay"><Check /></el-icon>
          </button>
        </div>
        <p v-if="reading" role="status">正在读取行程…</p>
        <p v-else-if="readError" role="alert">无法读取这份行程，请重新选择</p>
        <p v-else-if="importError" role="alert">{{ importError }}</p>
        <button class="primary" :disabled="!imported[sourceDay]?.activities?.length"
          @click="$emit('copy', imported[sourceDay].activities)">替换本日景点</button>
      </template>
      <template v-else>
        <p>{{ panel === 'reset' ? '所有日期将恢复到打开编辑器时的安排。' :
          uncertain ? '尚未收到保存结果。关闭后请重新打开行程，核实最新版本。' : '本次调整还没有保存，退出后将丢失这些改动。' }}</p>
        <div class="tool-grid">
          <button @click="$emit('close')">{{ uncertain ? '返回' : '继续编辑' }}</button>
          <button class="danger" @click="$emit('confirm')">{{ panel === 'reset' ? '确认还原' : '退出编辑' }}</button>
        </div>
      </template>
    </section>
  </div>
</template>

<script setup>
import { computed, onMounted, ref, watch } from 'vue'
import { Bottom, Calendar, Check, Close, Delete, Location, Plus, Refresh, Search, Top } from '@element-plus/icons-vue'
import { getHistoricalItineraryService } from '@/api/agent'

const props = defineProps({
  panel: String, index: Number, plan: Object, days: Array, active: Number, sources: Array,
  available: Array, loading: Boolean, optionError: Boolean, uncertain: Boolean
})
const importError = defineModel('importError', { type: String })
defineEmits(['close', 'retry', 'select', 'copy', 'move', 'remove', 'consult', 'confirm'])
const stop = computed(() => props.days[props.active][props.index])
const title = computed(() => ({
  places: stop.value ? '替换「' + stop.value.name + '」' : '添加景点',
  tools: stop.value?.name, consult: '选定范围咨询顾问', import: '按日组合',
  reset: '还原整份路线？', leave: '退出路线编辑？'
})[props.panel])
const sheet = ref()
const search = ref()
onMounted(() => (search.value || sheet.value).focus({ preventScroll: true }))
const query = ref('')
const choices = computed(() => props.available.filter(s => s.name.toLowerCase().includes(query.value.toLowerCase())))

const scope = ref([])
const periodStops = (day, period) => day.activities.filter(s => period === '全天' ||
  (s.visit.start < '12:00' ? '上午' : '下午') === period)
const selected = (day, period) => {
  const stops = periodStops(day, period)
  return stops.length > 0 && stops.every(s => scope.value.includes(s.id))
}
function choose(day, period) {
  const ids = periodStops(day, period).map(s => s.id)
  scope.value = selected(day, period)
    ? scope.value.filter(id => !ids.includes(id)) : [...new Set([...scope.value, ...ids])]
}
const description = computed(() => props.plan.dailySchedules.flatMap(day =>
  day.activities.filter(s => scope.value.includes(s.id)).map(s => '第' + day.day + '天' + s.name)).join('、'))

const source = ref()
const reading = ref(false)
const readError = ref(false)
const imported = ref([])
const sourceDay = ref(0)
watch([source, sourceDay], () => { importError.value = '' })
async function readSource(item) {
  if (reading.value && source.value === item) return
  source.value = item
  reading.value = true
  readError.value = false
  imported.value = []
  sourceDay.value = 0
  try {
    const { data } = await getHistoricalItineraryService(item.id)
    if (source.value !== item) return
    if (String(data?.planId) !== String(item.id) || data.destination !== props.plan.destination || !data.dailySchedules?.length) throw new Error()
    imported.value = data.dailySchedules
  } catch {
    if (source.value === item) readError.value = true
  } finally {
    if (source.value === item) reading.value = false
  }
}
</script>

<style scoped>
.veil {
  position: absolute; inset: 0; display: flex; align-items: flex-end; background: #0f284b54;
  z-index: 5; backdrop-filter: blur(2px);
}
section {
  display: flex; flex-direction: column; gap: 15px; width: 100%; max-height: 86%; outline: none;
  background: white; padding: 22px var(--route-pad) max(24px, env(safe-area-inset-bottom));
  border-radius: 24px 24px 0 0; box-shadow: 0 -10px 45px #11305a18;
}
header, .periods { display: flex; align-items: center; gap: 6px; }
h3 { margin: 0; flex: 1; font-size: 19px; }
h4 { margin: 20px 0 10px; font-size: 14px; }
p { margin: 0; color: #526880; }
.sheet-content { overflow: auto; overscroll-behavior: contain; }
.source { display: flex; align-items: center; justify-content: space-between; }
.source button { min-height: 36px; padding: 0 10px; color: var(--route-blue); }
.tool-grid { display: grid; grid-template-columns: repeat(auto-fit,minmax(min(95px,31%),1fr)); gap: 8px; }
.tool-grid button, .periods button, .retry { min-height: 46px; background: #f3f6fb; padding: 0 10px; flex-wrap: wrap; }
.tool-grid small { font-size: 12px; }
.danger { color: #bd402e; }
.search {
  display: flex; align-items: center; gap: 10px; background: #f0f5fc; padding: 0 16px; border-radius: 12px;
  color: #526e91; font-size: 19px; border: 1px solid transparent;
}
.search:focus-within { border-color: #86aefb; }
.search input { padding: 0; border: none; outline: none; background: none; color: var(--journal-ink); font: 16px var(--font-sans); width: 100%; height: 46px; }
.choice { width: 100%; min-height: 54px; text-align: left; padding: 8px 10px; gap: 12px; justify-content: flex-start; }
.choice b { margin-right: auto; }
.choice span { flex: 1; }
.choice .el-icon { color: var(--route-blue); }
small { font-size: 13px; color: #536d8c; }
.scope + .scope { padding-top: 14px; margin-top: 8px; border-top: 1px solid #e5ebf5; }
.periods b { margin-right: auto; }
.periods button { min-height: 36px; font-size: 13px; }
.scope label { display: flex; align-items: center; min-height: 40px; gap: 10px; cursor: pointer; }
input[type=checkbox] { width: 17px; height: 17px; accent-color: var(--route-blue); }
button[aria-pressed=true] { background: #e6f0ff; color: #174dc4; }
@media(max-height: 520px) {
  section { max-height: 96%; padding-block: 10px; gap: 7px; }
}
</style>
