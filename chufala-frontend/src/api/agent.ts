import request from '@/utils/request'
import { useTokenStore } from '@/stores/token'
import type { PlanRequest } from '@/utils/plan'
import { interactiveContract as contract, type CreatePlan, type Decision } from './interactivePlan'

const interactivePath = '/agent/interactive-plans'
const taskPath = (task: string) => interactivePath + '/' + encodeURIComponent(task)
const options = { quiet: true, timeout: 15000 }

async function checked<T>(result: Promise<unknown>, guard: (input: unknown) => input is { data: T }) {
  const body = await result
  if (!guard(body)) throw new Error('无法核对规划响应')
  return body.data
}

export const interactivePlans = {
  capabilities: () => checked(request.get(interactivePath + '/capabilities', options), contract.CapabilitiesResult),
  list: (params?: { cursor?: string, createRequestId?: string }) =>
    checked(request.get(interactivePath, { ...options, params }), contract.ListResult),
  snapshot: (task: string) => checked(request.get(taskPath(task), options), contract.SnapshotResult),
  events: (task: string) => '/api' + taskPath(task) + '/events',
  create: (body: CreatePlan, revision: string) => checked(request.post(interactivePath, body, {
    ...options, headers: revision && !body.plan.preferences.length ? { 'X-Preference-Revision': revision } : {}
  }), contract.CreatedResult),
  decide: (task: string, body: Decision) =>
    checked(request.post(taskPath(task) + '/decisions', body, options), contract.AcceptedResult),
  cancel: (task: string, key: string) => checked(request.delete(taskPath(task), {
    ...options, headers: { 'Idempotency-Key': key }
  }), contract.CancelledResult)
}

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

export const getPlanByTask = (taskId: string, quiet = false) =>
  request.get(`/agent/plan/task/${encodeURIComponent(taskId)}`, { quiet })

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
