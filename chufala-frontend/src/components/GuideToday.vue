<template>
  <section class="daily">
    <div class="overview">
      <div class="context">
        <span>{{ date === localDate ? '今日行程' : '手动预览' }}</span>{{ date }} · 第 {{ day.day }} 天
      </div>
      <h2>{{ current ? '当前站 · ' + current.name : stops.length ? '当天行程已完成' : '今天没有安排景点' }}</h2>
      <div v-if="current" class="current">
        <p v-if="current.visit"><b>{{ current.visit.start }}–{{ current.visit.end }}</b> · 预计停留 {{ current.visit.minutes }} 分钟</p>
        <p v-else>暂无预计停留时间</p>
        <p v-if="current.address || current.tip">{{ current.address || current.tip }}</p>
        <div class="tools">
          <button class="finish" @click="toggle(current)">标记完成</button>
          <button v-if="current.position" @click="$emit('navigate', current)"><el-icon><Guide /></el-icon>导航</button>
          <button @click="$emit('consult', current)">临时调整建议</button>
        </div>
        <p v-if="next" class="next">下一站 · {{ next.name }}　{{ next.visit?.start }}</p>
      </div>
      <div class="weather">
        <img v-if="day.weather && weatherIcon(day.weather)" :src="weatherIcon(day.weather)" alt="" />
        <b>{{ day.weather || '暂无预报' }} {{ day.temperature }}</b>
      </div>
      <small v-if="queried">查询于 {{ queried }}，出发前请刷新核实</small>
      <small v-else>未记录查询时间，请刷新核实</small>
      <div v-if="alerts && (rain || tight || change)" class="notice" role="status">
        <p v-if="change">{{ change }}</p>
        <p v-if="rain">当天预报有雨雪，建议出发前核实天气并准备雨具。</p>
        <p v-if="tight">当天首末站跨度达到 9 小时或安排了 6 站，建议预留更多休息时间。</p>
      </div>
    </div>

    <div class="schedule">
      <header>
        <h3>当日进度</h3>
        <span v-if="stops.length">已完成 {{ stops.length - remaining.length }} / {{ stops.length }}</span>
      </header>
      <progress v-if="stops.length" :max="stops.length" :value="stops.length - remaining.length" aria-label="已完成景点"></progress>
      <div v-for="stop in stops" :key="stop.id" class="line">
        <button :aria-pressed="stop === current" :disabled="done(stop)" @click="selected = stop.id">
          <el-icon v-if="done(stop)"><CircleCheckFilled /></el-icon>
          <time v-if="stop.visit">{{ stop.visit.start }}</time>{{ stop.name }}
        </button>
        <button @click="toggle(stop)">{{ done(stop) ? '撤回完成' : '完成' }}</button>
      </div>
      <div v-for="hotel in day.recommendHotels" :key="hotel.id" class="line stay">
        <b>当晚推荐 · {{ hotel.name }}</b>
        <router-link :to="'/hotel/detail/' + hotel.id">查看酒店</router-link>
      </div>
      <p v-if="!day.recommendHotels?.length">当晚无推荐住宿</p>
      <label><input type="checkbox" v-model="alerts" />天气和行程过紧提示</label>
      <small>按设备日期和手动选择显示，不使用定位。完成标记只保留在当前标签页，不会改变行程版本。</small>
    </div>
  </section>
</template>

<script setup>
import { computed, ref, watch, onMounted, onBeforeUnmount } from 'vue'
import { CircleCheckFilled, Guide } from '@element-plus/icons-vue'
import { weatherIcon } from '@/utils/weather'
import dayjs from 'dayjs'
const props = defineProps({ day:Object, date:String, change:String, storageKey:String })
defineEmits(['navigate','consult'])
const alerts = defineModel('alerts', { type:Boolean })
const selected = ref('')
const completed = ref([])
const localDate = ref(dayjs().format('YYYY-MM-DD'))
let timer
onMounted(() => { timer = setInterval(() => { localDate.value = dayjs().format('YYYY-MM-DD') }, 60000) })
onBeforeUnmount(() => clearInterval(timer))
const stops = computed(() => props.day.activities)
const done = stop => completed.value.includes(stop.id)
const remaining = computed(() => stops.value.filter(stop => !done(stop)))
const current = computed(() => remaining.value.find(stop => stop.id === selected.value) || remaining.value[0])
const next = computed(() => remaining.value[remaining.value.indexOf(current.value) + 1])
const queried = computed(() => props.day.weatherQueriedAt && dayjs(props.day.weatherQueriedAt).isValid()
  ? dayjs(props.day.weatherQueriedAt).format('YYYY-MM-DD HH:mm') : '')
const rain = computed(() => /雨|雪/.test(props.day.weather || ''))
const tight = computed(() => {
  const minutes = text => text ? Number(text.slice(0,2)) * 60 + Number(text.slice(3)) : NaN
  return stops.value.length >= 6 || minutes(stops.value.at(-1)?.visit?.end) - minutes(stops.value[0]?.visit?.start) >= 540
})
watch(() => props.storageKey, key => {
  selected.value = ''
  try {
    const list = JSON.parse(sessionStorage.getItem(key) || '[]')
    completed.value = Array.isArray(list) ? list : []
  } catch { completed.value = [] }
}, { immediate:true })
function toggle(stop) {
  if (done(stop)) completed.value = completed.value.filter(id => id !== stop.id)
  else {
    if (current.value === stop) selected.value = next.value?.id || ''
    completed.value.push(stop.id)
  }
  try { sessionStorage.setItem(props.storageKey, JSON.stringify(completed.value)) }
  catch { /* 无存储权限时，标记仅保留到切换日期。 */ }
}
</script>

<style scoped>
.daily {
  display: grid;
  grid-template-columns: minmax(0,1.4fr) minmax(0,1fr);
  gap: 20px;
  padding-top: 20px;
  font-size: 14px;
}
.overview, .schedule {
  padding: 24px;
  background: #fff;
  border-radius: 20px;
  border: 1px solid var(--journal-line);
  box-shadow: var(--journal-shadow);
}
.overview { background: linear-gradient(#ecf5ff, white 180px); }
.context, .weather, .tools, .line, header { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; }
.context, small, header span { font-size: 13px; color: var(--journal-sub); }
.context span { color: #1d58c6; font-weight: 600; }
h2 { margin: 12px 0; font-size: clamp(21px,2vw,30px); line-height: 1.4; letter-spacing: -.02em; }
h3 { margin: 0; font-size: 18px; }
p { margin: 6px 0; }
.current b { color: var(--journal-blue); font: 650 17px var(--font-num); }
.tools { margin: 18px 0; }
.next { font-weight: 600; margin: 14px 0; }
.weather { border-top: 1px solid var(--journal-line); padding-top: 16px; margin-top: 16px; }
.weather img { width: 26px; }
.notice { color: #854b1b; background: #fff6e8; padding: 6px 12px; border-radius: 10px; margin-top: 12px; }
header, .line { justify-content: space-between; }
progress { margin: 16px 0 8px; height: 6px; background: #e8eef7; border: 0; border-radius: 6px; width: 100%; overflow: hidden; accent-color: #198474; }
progress::-webkit-progress-bar { background: #e8eef7; }
progress::-webkit-progress-value { background: #198474; }
label, button, a {
  font: inherit;
  font-weight: 550;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  min-height: 44px;
  padding: 0 10px;
  cursor: pointer;
  border: 0;
  color: var(--journal-blue);
  background: transparent;
  border-radius: 10px;
  text-decoration: none;
}
.line { border-bottom: 1px solid var(--journal-line); padding-block: 4px; }
.line button:first-child { flex: 1; padding-left: 0; text-align: left; color: var(--journal-ink); }
.line button:disabled { color: #577568; text-decoration: line-through; cursor: default; }
.line button[aria-pressed=true] { color: var(--journal-blue); font-weight: 700; }
.stay b { flex: 1; }
.tools button { background: #eef4ff; padding: 0 16px; }
button.finish { background: var(--journal-blue); color: white; }
button.finish:hover { background: #1549ba; }
button:not(.finish):enabled:hover, a:hover { background: #e1edff; }
label { margin-top: 8px; color: #38516a; padding: 0; }
input { width: 17px; height: 17px; accent-color: var(--journal-blue); margin: 0; }
small { display: block; }
@media (max-width: 760px) {
  .daily { grid-template-columns: minmax(0,1fr); gap: 12px; padding-top: 12px; }
  .overview, .schedule { padding: 16px; border-radius: 16px; }
  .tools { gap: 5px; }
  .tools button { font-size: 13px; padding: 0 9px; justify-content: center; flex: auto; }
  .weather { margin-top: 12px; padding-top: 12px; }
  small { font-size: 12px; }
}
</style>
