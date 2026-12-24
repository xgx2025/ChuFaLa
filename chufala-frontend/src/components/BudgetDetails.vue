<template>
  <section class="budget-details">
    <div class="estimate" :class="{ excess }">
      <div class="headline">
        <span>{{ budgetLabel(summary) }}<template v-if="people > 1"> · {{ people }} 人</template><template v-if="days > 1"> · {{ days }} 天</template></span>
        <strong :class="{ long: summary.total >= 100000 }">{{ money(summary.total) }}</strong>
        <div v-if="people > 1 || days > 1" class="averages">
          <span v-if="people > 1">人均 <b>{{ money(summary.total / people) }}</b></span>
          <span v-if="days > 1">日均 <b>{{ money(summary.total / days) }}</b></span>
        </div>
      </div>
      <div v-if="knownPrice(limit) || excess" class="balance">
        <div class="comparison">
          <span v-if="knownPrice(limit)">总预算 <b>{{ money(limit) }}</b></span>
          <b v-if="usage" class="ratio">占预算 {{ usage.label }}</b>
        </div>
        <div v-if="usage" class="track" aria-hidden="true">
          <div :style="{ width: usage.width }"></div>
        </div>
        <div v-if="comparison && (excess || !hasMissingCosts(summary))" class="outcome">
          <el-icon><WarningFilled v-if="excess" /><CircleCheckFilled v-else /></el-icon>
          {{ comparison }}
        </div>
      </div>
    </div>
    <div v-if="summary.missing?.length" class="missing">
      <el-icon><InfoFilled /></el-icon>
      <span>未计入 {{ summary.missing.join('、') }}</span>
    </div>

    <slot />

    <div v-if="summary.roomNights != null && (summary.roomNights || summary.hotelAdjusted)" class="stay">
      <el-icon><House /></el-icon>住宿 {{ summary.roomNights }} 间夜
      <span v-if="summary.hotelAdjusted">已改选低价住宿</span>
      <span v-else-if="summary.hotelAdjusted === false">住宿未调整</span>
    </div>
    <details v-if="summary.estimateNote || $slots.notes" :open="capture" class="basis">
      <summary>估算说明</summary>
      <p v-if="summary.estimateNote">{{ summary.estimateNote }}</p>
      <slot name="notes" />
    </details>
  </section>
</template>

<script setup lang="ts">
import { computed } from 'vue'
import { CircleCheckFilled, House, InfoFilled, WarningFilled } from '@element-plus/icons-vue'
import { budgetComparison, budgetExcess, budgetLabel, hasMissingCosts, knownPrice, type BudgetSummary } from '@/utils/plan'
import { budgetUsage, money } from '@/utils/budget'

const props = withDefaults(defineProps<{
  summary: BudgetSummary
  limit?: number
  people?: number
  days?: number
  capture?: boolean
}>(), { people: 1, days: 1 })
const usage = computed(() => budgetUsage(props.summary.total, props.limit))
const comparison = computed(() => budgetComparison(props.summary, props.limit))
const excess = computed(() => budgetExcess(props.summary, props.limit) > 0)
</script>

<style scoped>
.budget-details {
  width: 100%;
  container-type: inline-size;
  color: #172f4e;
  font: 14px/1.55 var(--font-sans);
  font-variant-numeric: tabular-nums;
  overflow-wrap: anywhere;
}
.estimate {
  background: #f2f7fe;
  border-radius: 18px;
  overflow: hidden;
  --fill: #2864ed;
}
.headline {
  padding: 16px 20px 14px;
  color: #395574;
  background: linear-gradient(90deg, #e4f1ff 35%, #e4f1ffed 46%, transparent 78%),
    url('../assets/guide-panorama.svg') right 60% / min(65%, 300px) auto no-repeat, #e4f1ff;
}
.headline strong {
  display: block;
  color: #112f54;
  margin: 3px 0 5px;
  font: 700 36px/1.14 var(--font-num);
  letter-spacing: -.02em;
}
.headline strong.long { font-size: 26px; }
.averages, .comparison, .outcome, .missing, .stay {
  display: flex;
  align-items: center;
  gap: 5px 8px;
  font-size: 13px;
}
.averages, .comparison, .stay { flex-wrap: wrap; }
.averages { max-width: 64%; }
.averages b, .comparison b { font-family: var(--font-num); }
.averages span + span { border-left: 1px solid #b1c9df; padding-left: 9px; }
.balance { padding: 12px 20px 16px; }
.comparison { justify-content: space-between; color: #415877; }
.ratio { color: #164fc9; }
.track { background: #dce7f7; height: 8px; margin-top: 8px; border-radius: 9px; }
.track div { background: var(--fill); height: 100%; border-radius: inherit; }
.outcome { color: #077460; margin-top: 9px; font-weight: 600; }
.excess { --fill: #e56741; }
.excess .outcome, .excess .ratio { color: #b53815; }
.el-icon { flex: none; font-size: 16px; }
.missing {
  align-items: flex-start;
  margin-top: 12px;
  background: #fff6e9;
  color: #8c4b09;
  padding: 10px 14px;
  border-radius: 10px;
}
.missing .el-icon { margin-top: 2px; color: #c37419; }
.stay { color: #516781; margin-top: 14px; }
.stay span { padding-left: 8px; border-left: 1px solid #dde6f1; }
.basis { margin-top: 14px; border-top: 1px solid #e6edf6; color: #4e6783; font-size: 13px; }
.basis summary { padding: 12px 0; cursor: pointer; font-weight: 600; }
.basis p { margin: 0; line-height: 1.7; }
@container (max-width: 370px) {
  .headline, .balance { padding-inline: 14px; }
  .headline {
    background-size: 100% 100%, auto 100%;
    background-image: linear-gradient(90deg, #e4f1ff 42%, #e4f1fff5 59%, transparent 88%), url('../assets/guide-panorama.svg');
  }
  .headline strong { font-size: 30px; }
  .averages { font-size: 12px; }
}
@container (max-width: 305px) {
  .averages { align-items: start; flex-direction: column; gap: 0; }
  .averages span + span { padding-left: 0; border: 0; }
  .headline { background-size: 100% 100%, auto 100%; background-position: center, right -18px center; }
}
</style>
