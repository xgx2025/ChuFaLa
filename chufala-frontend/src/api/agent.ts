import request from '@/utils/request'
import { useTokenStore } from '@/stores/token'
import type { PlanRequest } from '@/utils/plan'

export const getTripPlanService = (plan: PlanRequest, revision?: string) =>
  request.post('/agent/plan', plan, {
    headers: revision && !plan.preferences.length ? { 'X-Preference-Revision': revision } : {}
  })

export const travelTags = ['自然风光', '历史文化', '美食探索', '休闲度假']
export interface TravelSettings {
  authorized: boolean
  tags: string[]
  revision: string | null
}

const preferencePath = '/agent/preferences'
export const getPreferences = () => request.get<TravelSettings>(preferencePath)
export const authorizePreferences = (tags: string[]) =>
  request.post<TravelSettings>(preferencePath, { consent: true, tags })
export const updatePreferences = (revision: string, tags: string[]) =>
  request.put<TravelSettings>(preferencePath, { revision, tags })
export const revokePreferences = () => request.delete(preferencePath)

export const cancelPlan = (taskId: string) =>
  request.delete(`/agent/plan/${encodeURIComponent(taskId)}`)

export const getPlanByTask = (taskId: string) =>
  request.get(`/agent/plan/task/${encodeURIComponent(taskId)}`)

export const cancelChat = (messageId: string) =>
  request.delete(`/agent/chat/stream/${encodeURIComponent(messageId)}`)

export type ProposalAction = 'confirm' | 'reject' | 'undo'
export const decideProposal = (plan: string, proposal: string, action: ProposalAction, baseVersion: number) =>
  request.post(`/agent/plan/${encodeURIComponent(plan)}/proposals/${encodeURIComponent(proposal)}/${action}`,
    { confirmed: true, baseVersion })

export const confirmBookingDraft = (draftId: string) =>
  request.post(`/hotelOrders/drafts/${encodeURIComponent(draftId)}/confirm`, { confirmed: true })

export const getPlanHistoryService = ()=>{
    return request.get('/agent/plan/history');
}
export const getPlanWeather = (id: string) =>
  request.get(`/agent/plan/${encodeURIComponent(id)}/weather`)

export const getPlanVersion = (id: string, version: number) =>
  request.get(`/agent/plan/${encodeURIComponent(id)}/versions/${version}`)

export const getEditOptions = (id: string) => request.get(`/agent/plan/${encodeURIComponent(id)}/options`)

interface Edit {
  baseVersion: number
  lockedIds: string[]
  days: { id: string, minutes: number }[][]
}
export const previewTripEdit = (id: string, edit: Edit) =>
  request.post(`/agent/plan/${encodeURIComponent(id)}/edits/preview`, edit)
export const confirmTripEdit = (id: string, edit: Edit, requestId: string, fingerprint: string) =>
  request.post(`/agent/plan/${encodeURIComponent(id)}/edits/confirm`, { ...edit, requestId, fingerprint, confirmed: true })

export const getHistoricalItineraryService = (id:any)=>{
    return request.get(`/agent/plan/${id}`);
}

export const sendChatStream = async (data: { message: string; conversationId?: string | null; model?: string; planId?: string | number | null; baseVersion?: number; lockedIds?: string[]; fileIds?: string[] }) => {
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
