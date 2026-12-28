<template>
  <div v-if="reply.proposal || reply.generationStatus || reply.drafts?.length || reply.notice" class="reply-details">
    <ProposalCard v-if="reply.proposal" :key="reply.proposal.proposalId" :card="reply.proposal" />
    <section v-for="draft in reply.drafts" :key="draft.draftId" class="booking-draft">
      <strong>酒店报价 · {{ draft.roomType }}</strong>
      <div>酒店编号 {{ draft.hotelId }} · {{ draft.roomCount }} 间</div>
      <div class="stay"><span>{{ draft.checkIn }} 入住</span><span>{{ draft.checkOut }} 退房</span></div>
      <b>合计 ¥{{ draft.totalPrice.toFixed(2) }}</b>
      <p v-if="draft.orderId" role="status">已创建订单 {{ draft.orderId }}</p>
      <p v-else-if="draft.invalid">报价不可用，请重新询价</p>
      <p v-else-if="now >= draft.expiresAt && !draft.retry && !draft.submitting">报价已过期，请重新询价</p>
      <template v-else>
        <p v-if="draft.retry">确认结果未知，请用原报价重试</p>
        <p v-else>报价有效至 {{ new Date(draft.expiresAt).toLocaleString('zh-CN', { hour12: false }) }}，确认后创建待支付订单。</p>
        <button type="button" :disabled="draft.submitting" @click="confirm(draft)">
          {{ draft.submitting ? '确认中…' : draft.retry ? '重试确认' : '确认预订' }}
        </button>
      </template>
    </section>
    <span v-if="showStatus && reply.generationStatus" role="status">{{ statuses[reply.generationStatus] }}</span>
    <span v-if="reply.notice">{{ showStatus ? ' · ' : '' }}{{ reply.notice }}</span>
    <button v-if="active && reply.generationStatus === 'GENERATING'" type="button"
      :disabled="reply.stopping" @click="stop">{{ reply.stopping ? '正在停止' : '停止生成' }}</button>
  </div>
</template>

<script setup lang="ts">
import ProposalCard from './ProposalCard.vue'
import { computed, onUnmounted, ref, watch } from 'vue'
import { ElMessage } from 'element-plus'
import { cancelChat, confirmBookingDraft } from '@/api/agent'
import type { AssistantReply, BookingDraft } from '@/utils/chatStream'

const props = defineProps<{ reply: AssistantReply, active?: string }>()
const statuses = { GENERATING: '生成中', CANCELLED: '已取消', FAILED: '生成失败', COMPLETED: '已完成' }
const showStatus = computed(() => !props.reply.progress?.length && props.reply.generationStatus &&
  (props.reply.generationStatus !== 'GENERATING' || (!props.active && !props.reply.connection)))
const now = ref(Date.now())
let timer: ReturnType<typeof setTimeout> | undefined
function updateExpiry() {
  clearTimeout(timer)
  now.value = Date.now()
  const next = Math.min(...(props.reply.drafts ?? []).map(d => d.expiresAt).filter(t => t > now.value))
  if (Number.isFinite(next)) timer = setTimeout(updateExpiry, Math.min(next - now.value, 2147483647))
}
watch(() => props.reply.drafts?.length, updateExpiry, { immediate: true })
onUnmounted(() => clearTimeout(timer))

async function stop() {
  if (!props.active || props.reply.stopping) return
  props.reply.stopping = true
  try {
    await cancelChat(props.active)
  } catch {
    props.reply.stopping = false
    ElMessage.warning('未能停止生成，请重试')
  }
}

async function confirm(draft: BookingDraft) {
  if (draft.submitting || draft.orderId || draft.invalid) return
  updateExpiry()
  if (now.value >= draft.expiresAt && !draft.retry) return
  draft.submitting = true
  try {
    const result = await confirmBookingDraft(draft.draftId)
    if (!result.data) throw new Error()
    draft.orderId = String(result.data)
  } catch (error) {
    const failure = error as { code?: unknown, response?: { status: number } }
    const status = failure.response?.status
    if (typeof failure.code === 'number' || status === 400 || status === 404) {
      draft.invalid = true
    } else {
      draft.retry = true
    }
  } finally {
    draft.submitting = false
  }
}
</script>

<style scoped>
.reply-details { margin-top: 6px; color: #526579; font-size: 12px; overflow-wrap: anywhere; }
.reply-details:empty { display: none; }
.reply-details > button:first-child { margin-inline-start: 0; }
.booking-draft { padding: 12px; margin-bottom: 8px; background: #f3faf9; border: 1px solid #bddcd8; border-radius: 10px; color: #1e4951; line-height: 1.7; font-size: 14px; }
.stay { display: flex; flex-wrap: wrap; column-gap: 12px; }
.stay span { white-space: nowrap; }
.booking-draft p { font-size: 12px; margin: 6px 0; }
button { margin-inline-start: 8px; background: white; color: #206579; border: 1px solid #b2ced4; padding: 5px 10px; border-radius: 6px; cursor: pointer; }
.booking-draft button { margin: 0; width: 100%; padding: 9px; background: #17646b; border: none; color: white; }
button:disabled { opacity: .65; cursor: wait; }
</style>
