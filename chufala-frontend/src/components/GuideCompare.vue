<template>
  <section>
    <label>对照行程
      <select v-model="choice">
        <optgroup v-if="version > 1" label="这份行程的早期版本">
          <option v-for="n in version - 1" :value="'v' + n" :key="n">第 {{ n }} 版</option>
        </optgroup>
        <optgroup v-if="others.length" label="规划历史">
          <option v-for="item in others" :key="item.id" :value="'h' + item.id">
            {{ item.destination }} · {{ item.startDate }} · {{ item.dayNum }} 天 · {{ item.people }} 人 · ¥{{ item.budget }}
          </option>
        </optgroup>
      </select>
    </label>
    <p>仅对比已保存的路线与估算，未计入项请单独核对。</p>
    <p v-if="loading" role="status">正在读取行程…</p>
    <button v-else-if="!other" @click="load">加载失败，重新读取</button>
    <div v-else class="columns">
      <section v-for="(plan, i) in [current, other]" :key="i">
        <small>{{ i ? '对照' : '当前' }} · {{ plan.planning?.constraints?.pace || '节奏未记录' }}</small>
        <h3>{{ plan.destination }} <small v-if="plan.version">第 {{ plan.version }} 版</small></h3>
        <p>{{ plan.startDate }} · {{ plan.people }} 人</p>
        <p v-if="plan.budgetSummary?.total != null">{{ budgetLabel(plan.budgetSummary) }}
          <b>¥{{ plan.budgetSummary.total.toLocaleString() }}</b></p>
        <p v-else>暂无费用明细</p>
        <small v-if="plan.budgetSummary?.missing?.length">未计入 {{ plan.budgetSummary.missing.join('、') }}</small>
        <p v-if="!plan.dailySchedules?.length">暂无每日安排</p>
      </section>
      <template v-for="n in Math.max(current.dailySchedules.length, other.dailySchedules?.length || 0)" :key="n">
        <div v-for="(day, index) in [current.dailySchedules[n-1], other.dailySchedules?.[n-1]]" :key="index">
          <b>第 {{ n }} 天</b>
          <p v-if="!day">无安排</p>
          <template v-else>
            <p>{{ day.activities?.length || 0 }} 站 · {{ duration(day.activities) }}</p>
            <p v-for="stop in day.activities" :key="stop.id" :class="{ change: !shared(n,stop) }">
              <small v-if="stop.visit">{{ stop.visit.start }}–{{ stop.visit.end }}</small> {{ stop.name }}
            </p>
            <small v-for="hotel in day.recommendHotels" :key="hotel.id">住 {{ hotel.name }}</small>
          </template>
        </div>
      </template>
    </div>
  </section>
</template>

<script setup>
import { computed, ref, watch } from 'vue'
import { getHistoricalItineraryService, getPlanVersion } from '@/api/agent'
import { budgetLabel } from '@/utils/plan'

const props = defineProps({ current: Object, history: Array })
const version = computed(() => props.current.version || 1)
const others = computed(() => props.history.filter(row => String(row.id) !== props.current.planId))
const choice = ref(version.value > 1 ? 'v' + (version.value - 1) : 'h' + others.value[0]?.id)
const other = ref()
const loading = ref(false)
let sequence = 0

async function load() {
  const seq = ++sequence
  const key = choice.value.slice(1)
  const revision = choice.value.startsWith('v')
  const id = revision ? props.current.planId : key
  loading.value = true
  other.value = undefined
  try {
    const { data } = revision ? await getPlanVersion(id, Number(key)) : await getHistoricalItineraryService(id)
    if (seq === sequence && data?.planId === id && (!revision || data.version === Number(key))) other.value = data
  } catch { /* 保留选择，允许重试 */ }
  finally { if (seq === sequence) loading.value = false }
}
watch(choice, load, { immediate: true })

function duration(stops) {
  if (!stops?.length || !stops.every(s => s.visit?.start && s.visit?.end)) return '时长未知'
  const minutes = time => Number(time.slice(0, 2)) * 60 + Number(time.slice(3))
  const total = minutes(stops.at(-1).visit.end) - minutes(stops[0].visit.start)
  return total > 0 ? total + ' 分钟' : '时长未知'
}
function shared(n, stop) {
  return [props.current, other.value].every(plan =>
    plan.dailySchedules?.[n-1]?.activities?.some(s => s.id === stop.id && s.visit?.start === stop.visit?.start && s.visit?.end === stop.visit?.end))
}
</script>

<style scoped>
section { font-size: 14px; color: #183555; overflow-wrap: anywhere; }
select, button { display: block; width: 100%; min-height: 44px; font: inherit; color: inherit; border: 1px solid #d8e3f2; background: #f6f9fd; border-radius: 10px; padding: 8px; margin-top: 8px; }
.columns { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 8px; margin-top: 16px; }
.columns > * { background: #f5f8fc; border-radius: 12px; padding: 12px; }
.columns > :nth-child(odd) { background: #edf4ff; }
.columns > section { border-top: 3px solid #90a5be; }
.columns > section:first-child { border-color: var(--c-primary-600); }
.change { color: #964609; font-weight: 600; }
h3, p { margin: 6px 0; }
small { display: block; color: #576c85; font-size: 12px; }
@media(max-width: 380px) {
  section { font-size: 13px; }
  .columns > * { padding: 9px; }
}
</style>
