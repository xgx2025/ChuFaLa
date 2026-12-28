<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { House, Ticket } from '@element-plus/icons-vue'
import dayjs from 'dayjs'
import type { useInteractivePlan } from '@/utils/useInteractivePlan'
import { labels, active } from '@/utils/interactiveProgress'
import { money } from '@/utils/budget'

const props = defineProps<{ state: ReturnType<typeof useInteractivePlan> }>()
const card = computed(() => props.state.view)
const estimate = computed(() => card.value?.estimate)
const title = ref<HTMLElement>()
const cancelling = ref(false)
const now = ref(Date.now())
const remaining = computed(() => Math.max(0, Math.ceil((Date.parse(card.value?.expiresAt || '') - now.value) / 1000)))
const fmt = (cents: number) => money(cents / 100)
const sources = { nightly_room: '房价或库存', attractions: '景点', hotels: '住宿', estimates: '费用', weather: '天气' }
const stages = {
  FetchCandidates: '筛选目的地', PlanItinerary: '编排行程', WeatherInquiry: '查询天气',
  DistanceCalculation: '计算路程', RecommendHotel: '匹配住宿', Budget: '复核预算', Save: '写入规划历史'
}
const heading = computed(() => {
  const v = card.value
  if (!v) return props.state.failed ? '暂时无法打开规划' : '正在读取你的规划'
  if (v.status === 'WAITING_CHOICE') return '想从哪里省一点？'
  if (v.status === 'WAITING_FINAL') return v.refresh ? '请确认更新后的估算' : '是否保留这份行程？'
  return labels[v.status]
})
const reason = {
  price_changed: '本次估算在预算内，仍需你重新确认。', limit: '已用完两次调整机会。',
  missing: '部分费用待确认，实际支出可能更高。', no_savings: '已没有可行的省钱方案。',
  over_budget: '每次只调整一项。费用齐全且未超预算时将自动保存。'
}
let tick: number | undefined
function focusTitle() {
  title.value?.focus({ preventScroll: true })
}
defineExpose({ focusTitle })
watch(() => card.value?.interactionId, async id => {
  cancelling.value = false
  window.clearInterval(tick)
  if (id) {
    now.value = Date.now()
    tick = window.setInterval(() => {
      now.value = Date.now()
      if (!remaining.value && !props.state.busy) {
        window.clearInterval(tick)
        props.state.sync()
      }
    }, 1000)
  }
  await nextTick()
  focusTitle()
  window.scrollTo({ top: 0, behavior: 'instant' })
}, { immediate: true })
onBeforeUnmount(() => window.clearInterval(tick))
</script>

<template>
  <section class="preview">
    <header>
      <div class="eyebrow">
        <span>{{ state.destination || '同行预算' }} · {{ card?.draftVersion ? '草稿 d' + card.draftVersion : '预算规划' }}</span>
        <span v-if="estimate && card">已调整 {{ card.revisionCount }} / {{ card.maxRevisions }} 次</span>
      </div>
      <h1 ref="title" tabindex="-1">{{ heading }}</h1>
      <p v-if="card?.refresh" class="warning" role="alert">
        {{ card.refresh.sources.map(s => sources[s]).join('、') }}有变化，原选择已失效。
        草稿 d{{ card.refresh.previousDraftVersion }} 为 {{ fmt(card.refresh.previousTotalCents) }}，
        现为 {{ fmt(estimate!.totalCents) }}。请重新选择。
      </p>
      <p v-if="card?.reason">{{ reason[card.reason] }}</p>
      <p v-if="card && active(card.status)" class="stage">{{ stages[card.stage] }}…</p>
      <p v-if="card?.status === 'RECONCILING'">执行结果需要核对。请稍后从预算任务查看，避免重复提交。</p>
      <p v-if="card && ['CANCELLED','EXPIRED','FAILED'].includes(card.status)">这份草稿没有保存到行程历史，可返回重新规划。</p>
    </header>
    <p v-if="state.message" role="status" class="note">{{ state.message }}</p>
    <template v-if="card && estimate">
      <div class="totals">
        <div>{{ estimate.missing.length ? '已知小计' : '同行估算' }}<strong>{{ fmt(estimate.totalCents) }}</strong></div>
        <div>总预算<strong>{{ fmt(estimate.limitCents) }}</strong></div>
        <div v-if="estimate.overBudgetCents" class="excess">超出<strong>{{ fmt(estimate.overBudgetCents) }}</strong></div>
      </div>
      <p v-if="estimate.missing.length" class="warning">尚未计入 {{ estimate.missing.join('、') }}，无法判断完整费用。</p>
      <details>
        <summary>费用明细与估算范围</summary>
        <div class="costs"><span>门票 {{ fmt(estimate.ticketsCents) }}</span><span>住宿 {{ fmt(estimate.lodgingCents) }}（{{ estimate.roomNights }} 间夜）</span>
          <span>交通 {{ fmt(estimate.transportCents) }}</span><span>餐饮 {{ fmt(estimate.mealsCents) }}</span></div>
        <p>{{ estimate.basis }} · {{ dayjs(estimate.estimatedAt).format('MM-DD HH:mm') }} 估算</p>
      </details>
      <p class="scope">不含{{ estimate.excluded.join('、') }}。仅用于规划，不订房或扣款。</p>
      <div class="options">
        <article v-for="option in card.options" :key="option.optionId" :class="{ chosen: state.selected === option.optionId }">
          <template v-if="option.change">
            <h2><el-icon><House v-if="option.change.direction === 'lodging'" /><Ticket v-else /></el-icon>
              {{ option.change.direction === 'lodging' ? '只换住宿' : '只换景点' }}
              <b>省 {{ fmt(option.change.savingsCents) }}</b>
            </h2>
            <p>第 {{ option.change.day }} 天 · {{ option.description }}</p>
            <p>{{ option.change.direction === 'lodging' ? '保留全部景点和其他晚的住宿' : '保留住宿和其他景点，重新安排当天时间' }}</p>
            <div class="result">{{ estimate.missing.length ? '调整后已知小计' : '调整后预计' }} <strong>{{ fmt(option.estimatedCents) }}</strong>
              <small v-if="option.estimatedCents > estimate.limitCents">仍超出 {{ fmt(option.estimatedCents - estimate.limitCents) }}</small>
            </div>
          </template>
          <p v-else>{{ estimate.missing.length ? '我了解仍有费用未计入。' : '' }}确认后将把当前草稿保存到规划历史。</p>
          <button class="choose" :disabled="state.busy || state.failed || !state.capability?.canResume || !remaining || cancelling"
            @click="state.act(option.optionId)">
            <template v-if="option.change">
              {{ option.change.direction === 'lodging' ? '选择换住宿' : '选择换景点' }}
              <small>费用齐全且未超预算时自动保存</small>
            </template>
            <template v-else-if="estimate.overBudgetCents">接受超支 {{ fmt(estimate.overBudgetCents) }} 并保存</template>
            <template v-else>{{ estimate.missing.length ? '接受缺项并保存' : '确认新估算并保存' }}</template>
          </button>
        </article>
      </div>
      <p v-if="!state.capability?.canResume" class="warning">暂时无法继续调整，待办仍保留。请稍后刷新。</p>
      <p class="deadline" v-if="card.expiresAt">
        {{ dayjs(card.expiresAt).format('YYYY-MM-DD HH:mm:ss') }} 前有效（本地时间） ·
        {{ remaining ? '还剩 ' + Math.floor(remaining / 3600) + ' 小时 ' + Math.floor(remaining / 60) % 60 + ' 分 ' + remaining % 60 + ' 秒' : '已到截止时间，请刷新核对' }}
      </p>
    </template>
    <footer>
      <template v-if="cancelling && card?.actions.includes('cancel') && !state.failed">
        <span>取消后不会保存这份草稿。</span>
        <button :disabled="state.busy" @click="cancelling = false">继续规划</button>
        <button class="danger" :disabled="state.busy" @click="cancelling = false; state.act()">确认取消</button>
      </template>
      <template v-else>
        <button :disabled="state.busy" @click="state.leave">{{ card?.actions.length || card?.status === 'SAVING' ? '稍后再看' : '返回规划' }}</button>
        <button v-if="state.task" :disabled="state.busy" @click="state.sync">刷新状态</button>
        <button v-if="state.failed && state.creating" :disabled="state.busy" @click="state.retry">重试原请求</button>
        <button v-if="card?.actions.includes('cancel')" class="danger" :disabled="state.busy || state.failed" @click="cancelling = true">取消规划</button>
      </template>
    </footer>
  </section>
</template>

<style scoped>
.preview {
  background: white; border: 1px solid var(--journal-line); border-radius: 24px; overflow: hidden;
  max-width: 920px; margin: auto; box-shadow: var(--journal-shadow); --g: clamp(16px, 4vw, 40px);
  padding: 0 var(--g) 20px;
}
header { background: linear-gradient(108deg,#e1f1ff,#eff8f9); margin: 0 calc(-1 * var(--g)); padding: 24px var(--g); }
.eyebrow, h2, .totals, .costs, footer, .result { display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
.eyebrow { justify-content: space-between; color: #245790; font-size: 14px; font-weight: 600; }
h1 { font-size: clamp(23px, 3vw, 32px); margin: 10px 0 0; outline: none; }
p { color: #455f7b; font-size: 14px; margin: 6px 0 0; }
.totals { gap: 14px 8%; margin: 22px 0 12px; color: var(--journal-sub); font-size: 14px; }
strong { display: block; font: 700 clamp(22px, 2.5vw, 30px)/1.4 var(--font-num); color: var(--journal-ink); }
.excess strong, .danger { color: #ad4020; }
.warning, .note { padding: 10px 14px; background: #fff5e7; color: #863d13; border-radius: 10px; margin-block: 12px; }
.note { background: #edf5ff; color: #215491; }
details { font-size: 14px; }
summary { color: #2259be; cursor: pointer; padding: 6px 0; }
.costs { gap: 6px 20px; }
.scope, .deadline { color: var(--journal-sub); font-size: 13px; }
.options { display: grid; grid-template-columns: repeat(auto-fit, minmax(min(100%, 305px), 1fr)); gap: 16px; margin: 22px 0 16px; }
article { border: 1px solid #cedcf1; border-radius: 18px; padding: clamp(14px, 2vw, 22px); display: flex; flex-direction: column; }
article.chosen { border-color: #326bf2; background: #f6faff; }
h2 { margin: 0 0 8px; font-size: 19px; }
.el-icon { color: var(--journal-blue); }
h2 b { font-size: 15px; margin-left: auto; color: #087660; }
.result { margin-top: auto; padding-top: 14px; font-size: 14px; color: var(--journal-sub); }
.result small { color: #973d16; }
button { font: 550 14px/1.4 var(--font-sans); min-height: 44px; padding: 8px 12px; cursor: pointer;
  border: none; border-radius: 12px; color: inherit; background: transparent; }
button:hover:enabled { background: #eff5ff; }
button:disabled { opacity: .55; cursor: not-allowed; }
.choose { background: var(--journal-blue); color: white; margin-top: 16px; font-size: 15px; }
.choose small { display: block; font-weight: 400; font-size: 12px; margin-top: 3px; }
.choose:hover:enabled { background: #184ac1; }
footer { border-top: 1px solid var(--journal-line); margin-top: 18px; padding-top: 14px; gap: 4px; }
.danger { margin-left: auto; }
@media(max-width: 520px) { footer button { padding-inline: 7px; } .totals { gap: 14px 5%; } }
</style>
