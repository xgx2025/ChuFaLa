<template>
  <section class="proposal" aria-label="行程差异">
    <header>第 {{ card.diff.day }} 天 · 上午避雨方案</header>
    <small>基于第 {{ card.baseVersion }} 版 · 只替换上午室外景点</small>
    <div class="compare">
      <section v-for="key in sides" :key="key">
        <strong>{{ key === 'before' ? '原行程' : '建议行程' }}</strong>
        <div v-for="(stop, i) in card.diff[key].stops" :key="stop.id" class="stop"
          :class="{ changed: card.diff.before.stops[i]?.id !== card.diff.after.stops[i]?.id }">
          <strong v-if="card.diff.before.stops[i]?.id !== card.diff.after.stops[i]?.id">{{ key === 'before' ? '原景点' : '替换为' }}</strong>
          <time>{{ stop.start }}–{{ stop.end }}</time>
          <b>{{ stop.name }}</b>
          <small>{{ stop.price == null || stop.price < 0 ? '门票待核实' : '每人 ¥' + stop.price }}</small>
          <p v-if="stop.transitMinutes">{{ stop.distance }} · 约 {{ stop.transitMinutes }} 分钟，另休息 {{ stop.restMinutes }} 分钟</p>
        </div>
        <div>当晚住宿 · {{ card.diff[key].hotels.join('、') || '未安排' }}</div>
        <b>{{ card.diff[key].missing.length ? '已知小计' : '全程估算' }} ¥{{ card.diff[key].total.toFixed(2) }}</b>
        <p v-if="card.diff[key].missing.length">未计入 {{ card.diff[key].missing.join('、') }}</p>
      </section>
    </div>
    <p>提案保留提交时的锁定项。住宿不变，已有订单不受影响。撤销会另存一个版本。</p>
    <div role="status">
      <template v-if="conflict">行程或提案已更新，请打开最新行程重新比较。</template>
      <template v-else-if="retry">未收到结果，请重试原操作。</template>
      <template v-else-if="card.status === 'REJECTED'">已拒绝，原行程未变。</template>
      <template v-else-if="card.status === 'UNDONE'">已撤销，保存为第 {{ card.undoneVersion }} 版。</template>
      <template v-else-if="card.status === 'APPLIED'">已确认第 {{ card.appliedVersion }} 版。</template>
    </div>
    <footer>
      <button v-if="conflict" :disabled="pending" @click="refresh">打开最新行程</button>
      <button v-else-if="retry" :disabled="pending" @click="decide(retry)">重试{{ labels[retry] }}</button>
      <template v-else-if="card.status === 'PENDING'">
        <button :disabled="pending" @click="decide('confirm')">确认调整</button>
        <button class="secondary" :disabled="pending" @click="decide('reject')">保留原安排</button>
      </template>
      <button v-else-if="card.status === 'APPLIED'" :disabled="pending" @click="decide('undo')">撤销调整</button>
    </footer>
  </section>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { ElMessage } from 'element-plus'
import { decideProposal, getHistoricalItineraryService, type ProposalAction } from '@/api/agent'
import type { TripProposal } from '@/utils/chatStream'
import { activeTrip } from '@/utils/activeTrip'

const props = defineProps<{ card: TripProposal }>()
const sides = ['before', 'after'] as const
const labels = { confirm: '确认调整', reject: '拒绝提案', undo: '撤销调整' }
const pending = ref(false)
const retry = ref<ProposalAction>()
const conflict = ref(false)

async function refresh() {
  pending.value = true
  try {
    const id = props.card.planId
    if (activeTrip.value?.planId === id) {
      const result = await getHistoricalItineraryService(id)
      if (activeTrip.value?.planId === id) activeTrip.value.update(result.data)
      ElMessage.success('已刷新规划页，请按最新版重新提问')
    } else window.open('/share?id=' + encodeURIComponent(id), '_blank', 'noopener')
  } catch { ElMessage.warning('读取失败，请重试') }
  finally { pending.value = false }
}

async function decide(action: ProposalAction) {
  if (pending.value || conflict.value) return
  pending.value = true
  const card = props.card
  const base = action === 'undo' ? card.appliedVersion! : card.baseVersion
  try {
    const { data } = await decideProposal(card.planId, card.proposalId, action, base)
    const expected = { confirm: 'APPLIED', reject: 'REJECTED', undo: 'UNDONE' }
    if (data?.status !== expected[action] || (action !== 'reject' && (!data.plan || data.plan.planId !== card.planId
      || data.version !== base + 1 || data.plan.version !== data.version))) throw new Error()
    card.status = data.status
    if (action === 'confirm') card.appliedVersion = data.version
    if (action === 'undo') card.undoneVersion = data.version
    retry.value = undefined
    if (data.plan && activeTrip.value?.planId === card.planId) activeTrip.value.update(data.plan)
  } catch (error) {
    const status = (error as { response?: { status: number } }).response?.status
    if (status === 409 || status === 404) conflict.value = true
    else retry.value = action
  } finally { pending.value = false }
}
</script>

<style scoped>
.proposal { container-type:inline-size; color:#24394b; background:#fff; border:1px solid #cfdbdf; border-radius:14px; padding:14px; margin:6px 0; font-size:14px; line-height:1.65; }
header { font-size:16px; font-weight:700; }
small, p { color:#536779; font-size:12px; }
p { margin:4px 0; }
.compare { display:grid; gap:8px; margin:12px 0; }
@container (min-width:260px) { .compare { grid-template-columns:repeat(2,minmax(0,1fr)); } }
.compare section { background:#f4f6f9; border-radius:9px; padding:10px; }
.compare section + section { background:#edf8f4; color:#115649; }
.stop { margin:8px 0; border-bottom:1px solid #d4e1df; padding-bottom:6px; }
.changed { border-left:3px solid #d68942; padding-left:8px; }
.changed strong { display:block; color:#904912; }
time, .stop small { display:block; font-variant-numeric:tabular-nums; }
footer { display:flex; gap:8px; flex-wrap:wrap; }
button { font:inherit; border:none; border-radius:8px; background:#166854; color:white; cursor:pointer; padding:7px 12px; margin-top:8px; }
button.secondary { color:#334558; background:#eef2f5; }
button:disabled { opacity:.6; cursor:wait; }
button { min-height:44px; }
</style>
