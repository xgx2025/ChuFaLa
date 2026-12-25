<template>
  <section class="review">
    <div v-if="result.budgetSummary?.total != null" class="cost">
      <BudgetDetails :summary="result.budgetSummary" :limit="plan.budget" />
    </div>
    <section v-for="(day, i) in result.dailySchedules" :key="day.day" class="review-day">
      <h3>第 {{ day.day }} 天 <span v-if="dirty[i]">已调整</span></h3>
      <details>
        <summary>查看原安排</summary>
        <p v-for="stop in plan.dailySchedules[i].activities" :key="stop.id">
          {{ stop.visit.start }}–{{ stop.visit.end }}　{{ stop.name }}
        </p>
      </details>
      <div v-for="stop in day.activities" :key="stop.id" class="visit">
        <b>{{ stop.visit.start }}–{{ stop.visit.end }}</b>
        <strong>{{ stop.name }}</strong>
        <small v-if="stop.visit.transitMinutes">
          <el-icon><Van /></el-icon>{{ stop.distance }} · 约 {{ stop.visit.transitMinutes }} 分钟 · 休息 {{ stop.visit.restMinutes }} 分钟
        </small>
      </div>
    </section>
  </section>
</template>

<script setup>
import { Van } from '@element-plus/icons-vue'
import BudgetDetails from './BudgetDetails.vue'
defineProps({ plan: Object, result: Object, dirty: Array })
</script>

<style scoped>
.review { padding: 20px var(--route-pad); }
.cost, .review-day { background: #fff; border-radius: 16px; border: 1px solid #e1eaf6; padding: 16px 18px; }
.cost { background: linear-gradient(110deg, #e2f6f4, #f9fdfd); border-color: #d2eae7; }
.review-day { margin-top: 14px; }
h3 { margin: 0; font-size: 17px; }
h3 span { color: var(--route-blue); font-size: 12px; background: #edf4ff; padding: 3px 7px; border-radius: 6px; margin-left: 6px; }
details { margin: 10px 0; font-size: 13px; color: #5b708a; }
summary { cursor: pointer; padding: 5px 0; }
p { margin: 3px 0; }
.visit { display: grid; grid-template-columns: auto 1fr; gap: 5px 14px; padding: 10px 0; border-top: 1px dashed #dae3f1; }
.visit:last-child { padding-bottom: 0; }
b { color: #215fd5; }
small { grid-column: 1 / -1; font-size: 13px; color: #59728c; }
small .el-icon { vertical-align: middle; margin-right: 5px; }
</style>
