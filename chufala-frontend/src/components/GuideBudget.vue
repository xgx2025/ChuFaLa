<template>
  <section>
    <PlanningNotes :planning="planning" />
    <BudgetDetails :summary="summary" :limit="limit" />
    <p v-for="item in summary.breakdown" :key="item.category">
      {{ item.category || '其他费用' }}
      <strong>{{ item.amount == null ? '待确认' : '¥' + item.amount.toLocaleString() }}</strong>
    </p>
    <div v-if="summary.total > 0 && summary.breakdown?.length" ref="chart" style="height:230px"></div>
  </section>
</template>

<script setup>
import { onMounted, onBeforeUnmount, ref } from 'vue'
import * as echarts from 'echarts'
import BudgetDetails from './BudgetDetails.vue'
import PlanningNotes from './PlanningNotes.vue'

const props = defineProps({ summary: Object, limit: Number, planning: Object })
const chart = ref()
let instance
const observer = new ResizeObserver(() => instance?.resize())
onMounted(() => {
  if (!chart.value) return
  instance = echarts.init(chart.value)
  observer.observe(chart.value)
  instance.setOption({
    animation: !matchMedia('(prefers-reduced-motion: reduce)').matches,
    tooltip: { trigger: 'item', renderMode: 'richText' },
    legend: { bottom: 0 },
    series: [{
      type: 'pie', radius: ['42%', '68%'], center: ['50%', '40%'], label: { show: false },
      color: ['#d9a061','#4b9485','#6ea4bd','#d17d6d','#9daeb5'],
      data: props.summary.breakdown.filter(item => item.amount != null)
        .map(item => ({ name: item.category, value: item.amount }))
    }]
  })
})
onBeforeUnmount(() => {
  observer.disconnect()
  instance?.dispose()
})
</script>

<style scoped>
p { display:flex; justify-content:space-between; border-bottom:1px solid #dbe5e6; padding:12px 0; margin:0; }
</style>
