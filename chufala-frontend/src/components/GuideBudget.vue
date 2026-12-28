<template>
  <BudgetDetails :summary="summary" :limit="limit" :people="people" :days="days" :capture="capture">
    <p v-if="planning?.workflow === 'budget-lg-v1'" class="incomplete">已保存行程的同行估算，实际价格和余量以预订时为准。</p>
    <section v-if="rows.length" class="breakdown">
      <header>
        <h3>费用构成</h3>
        <div v-if="people > 1 && summary.total > 0 && !capture" class="units" role="group" aria-label="分项金额">
          <button type="button" :aria-pressed="!perPerson" @click="perPerson = false">合计</button>
          <button type="button" :aria-pressed="perPerson" @click="perPerson = true">人均</button>
        </div>
      </header>
      <div v-if="active?.ratio" class="ring" aria-hidden="true">
        <div ref="chart" class="plot"></div>
        <div class="center">
          <span>{{ active.label }}占比</span>
          <b>{{ percent(active.ratio) }}</b>
        </div>
      </div>
      <p v-else-if="summary.total > 0" class="incomplete">分项与小计不符，暂不显示占比</p>
      <div class="items">
        <component :is="row.selectable ? 'button' : 'div'"
          v-for="(row, index) in rows" :key="row.name + index"
          :type="row.selectable ? 'button' : undefined"
          :aria-pressed="row.selectable ? active === row : undefined"
          class="item" :style="{ '--color': row.color }"
          @click="select(index)" @mouseenter="select(index)" @focus="select(index)">
          <span class="symbol"><el-icon><component :is="row.icon" /></el-icon></span>
          <span class="category">{{ row.label }}</span>
          <span class="share">{{ row.ratio == null ? '' : percent(row.ratio) }}</span>
          <b>{{ row.amount == null ? '待确认' : money(row.amount / divisor) }}</b>
        </component>
      </div>
    </section>
    <p v-else class="incomplete">暂无分类明细</p>
    <template v-if="planning?.notes?.length || planning?.ranges?.length" #notes>
      <PlanningNotes :planning="planning" />
    </template>
  </BudgetDetails>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, ref, watch } from 'vue'
import { Dish, House, Ticket, Van, Wallet } from '@element-plus/icons-vue'
import { init, use, type ECharts } from 'echarts/core'
import { PieChart } from 'echarts/charts'
import { SVGRenderer } from 'echarts/renderers'
import { costRows, money, percent } from '@/utils/budget'
import type { BudgetSummary } from '@/utils/plan'
import BudgetDetails from './BudgetDetails.vue'
import PlanningNotes from './PlanningNotes.vue'

use([PieChart, SVGRenderer])

const props = withDefaults(defineProps<{
  summary: BudgetSummary
  limit?: number
  people?: number
  days?: number
  planning?: (NonNullable<InstanceType<typeof PlanningNotes>['$props']['planning']> & { workflow?: string }) | null
  capture?: boolean
}>(), { people: 1 })

const categories = new Map([
  ['住宿', { color: '#326bf2', icon: House }],
  ['门票', { color: '#0cb49c', icon: Ticket }],
  ['餐饮', { color: '#ff9941', icon: Dish }],
  ['交通', { color: '#9275eb', icon: Van }],
])
const rows = computed(() => costRows(props.summary).map(row => {
  const label = row.name.replace(/费用$/, '') || row.name
  const style = categories.get(label) ?? { color: '#7187a2', icon: Wallet }
  return { ...row, label, ...style, selectable: !!row.ratio && !props.capture }
}))
const perPerson = ref(false)
const divisor = computed(() => !props.capture && perPerson.value && props.people > 1 ? props.people : 1)
const selected = ref(0)
const active = computed(() => rows.value[selected.value])

function select(index: number) {
  if (rows.value[index]?.selectable) selected.value = index
}

const chart = ref<HTMLDivElement>()
let instance: ECharts | undefined
const observer = new ResizeObserver(() => instance?.resize())
function dispose() {
  observer.disconnect()
  instance?.dispose()
  instance = undefined
}
watch(rows, () => { selected.value = 0 })
watch(selected, (index, previous) => {
  instance?.dispatchAction({ type: 'downplay', seriesIndex: 0, dataIndex: previous })
  instance?.dispatchAction({ type: 'highlight', seriesIndex: 0, dataIndex: index })
})
watch([chart, rows], ([container, items]) => {
  dispose()
  if (!container) return
  instance = init(container, undefined, { renderer: 'svg' })
  instance.setOption({
    animation: !props.capture && !matchMedia('(prefers-reduced-motion: reduce)').matches,
    animationDuration: 420,
    series: [{
      type: 'pie', radius: ['66%', '92%'], label: { show: false },
      silent: props.capture, emphasis: { scaleSize: 4 },
      itemStyle: { borderWidth: 3, borderColor: '#fff', borderRadius: 6 },
      data: items.filter(item => item.ratio).map(item => ({
        name: item.label, value: item.amount, itemStyle: { color: item.color },
      })),
    }],
  })
  if (!props.capture) {
    instance.dispatchAction({ type: 'highlight', seriesIndex: 0, dataIndex: 0 })
    instance.on('mouseover', event => select(event.dataIndex))
    instance.on('click', event => select(event.dataIndex))
  }
  observer.observe(container)
}, { flush: 'post' })
onBeforeUnmount(dispose)
</script>

<style scoped>
.breakdown { margin-top: 20px; }
header, .units, .symbol, .center { display: flex; align-items: center; }
header { justify-content: space-between; gap: 8px; }
h3 { font-size: 17px; margin: 0; }
button { color: inherit; font: inherit; cursor: pointer; border: none; background: none; }
.units { background: #f0f4fa; border-radius: 10px; padding: 3px; }
.units button { border-radius: 8px; min-width: 52px; height: 32px; font-size: 13px; color: #546881; }
.units [aria-pressed=true] { background: white; color: #205ade; font-weight: 600; box-shadow: 0 1px 5px #243f6017; }
.ring { position: relative; margin: 6px auto 10px; width: 200px; max-width: 100%; aspect-ratio: 1; }
.plot { width: 100%; height: 100%; }
.center {
  position: absolute;
  inset: 0;
  flex-direction: column;
  justify-content: center;
  pointer-events: none;
  color: #586f89;
  font-size: 13px;
}
.center span { max-width: 50%; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
.center b { font: 700 26px/1.3 var(--font-num); color: #153354; }
.item {
  display: grid;
  grid-template-columns: 34px minmax(0, 1fr) auto minmax(28%, auto);
  width: 100%;
  gap: 12px;
  align-items: center;
  padding: 9px 12px;
  border-radius: 12px;
  text-align: left;
  transition: background .18s;
}
.item[aria-pressed=true] { background: color-mix(in srgb, var(--color) 7%, white); }
.symbol {
  justify-content: center;
  background: color-mix(in srgb, var(--color) 12%, white);
  color: color-mix(in srgb, var(--color) 88%, #1b365a);
  height: 34px;
  border-radius: 10px;
  font-size: 19px;
}
.category { font-weight: 550; }
.share { font: 14px var(--font-num); text-align: right; color: #576d87; }
.item b { text-align: right; font: 650 17px var(--font-num); }
.incomplete { color: #5b708a; font-size: 13px; margin: 12px 0; }
@container (max-width: 370px) {
  .ring { width: 168px; }
  .center b { font-size: 22px; }
  .item { gap: 8px; padding: 6px; }
  .item b { font-size: 15px; }
}
</style>
