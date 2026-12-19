import request from '@/utils/request'
import { useTokenStore } from '@/stores/token'
import type { PlanRequest } from '@/utils/plan'

export const getTripPlanService = (plan: PlanRequest) => request.post('/agent/plan', plan)

export const cancelPlan = (taskId: string) =>
  request.delete(`/agent/plan/${encodeURIComponent(taskId)}`)

export const getPlanByTask = (taskId: string) =>
  request.get(`/agent/plan/task/${encodeURIComponent(taskId)}`)

export const cancelChat = (messageId: string) =>
  request.delete(`/agent/chat/stream/${encodeURIComponent(messageId)}`)

export const confirmBookingDraft = (draftId: string) =>
  request.post(`/hotelOrders/drafts/${encodeURIComponent(draftId)}/confirm`, { confirmed: true })

export const getPlanHistoryService = ()=>{
    return request.get('/agent/plan/history');
}
export const getHistoricalItineraryService = (id:any)=>{
    return request.get(`/agent/plan/${id}`);
}

export const sendChatStream = async (data: { message: string; conversationId?: string | null; model?: string; planId?: string | number | null; fileIds?: string[] }) => {
  const tokenStore = useTokenStore()
  return fetch('/api/agent/chat', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Authorization': `Bearer ${tokenStore.accessToken}`
    },
    body: JSON.stringify(data)
  })
}

export const getChatHistoryService = () => {
    return request.get('/agent/chat/history');
}

export const getChatMessagesService = (id: any) => {
    return request.get(`/agent/chat/${id}`);
}

export const deleteConversationService = (id: any) => {
    return request.delete(`/agent/chat/${id}`);
}

export const uploadChatImageService = (formData: FormData) => {
    return request.post('/agent/chat-image', formData, {
      headers: { 'Content-Type': 'multipart/form-data' }
    });
}