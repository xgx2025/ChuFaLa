<template>
  <div class="budget-details">
    <div class="budget-line">
      <span>{{ budgetLabel(summary) }}</span>
      <strong>¥ {{ summary.total.toLocaleString('zh-CN') }}</strong>
    </div>
    <p v-if="comparison" :class="{ excess: comparison.includes('超额') }">{{ comparison }}</p>
    <p v-if="summary.roomNights != null">
      住宿 {{ summary.roomNights }} 间夜
      <span v-if="summary.hotelAdjusted"> · 已改选低价住宿</span>
      <span v-else-if="summary.hotelAdjusted === false"> · 住宿未调整</span>
    </p>
    <p v-if="summary.missing?.length" class="missing">未计入 {{ summary.missing.join('、') }}</p>
    <p v-if="summary.estimateNote" class="note">{{ summary.estimateNote }}</p>
  </div>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { budgetComparison, budgetLabel, type BudgetSummary } from '@/utils/plan'

const props = defineProps<{ summary: BudgetSummary, limit?: number }>()
const comparison = computed(() => budgetComparison(props.summary, props.limit))
</script>

<style scoped>
.budget-details { width: 100%; color: #35536a; font-size: 14px; line-height: 1.6; overflow-wrap: anywhere; }
.budget-line { display: flex; flex-wrap: wrap; align-items: baseline; justify-content: space-between; gap: 4px; }
.budget-line strong { font-size: 24px; color: #185a73; font-variant-numeric: tabular-nums; }
p { margin: 5px 0; }
.missing, .excess { color: #914508; font-weight: 600; }
.note { margin: 8px 0 12px; font-size: 13px; color: #536677; }
</style>
