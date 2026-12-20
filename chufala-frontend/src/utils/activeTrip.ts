import { shallowRef } from 'vue'

// Only the plan currently displayed on the planning page can be attached to a new chat.
export const activeTrip = shallowRef<{
  planId: string
  destination: string
  baseVersion: number
  lockedIds: string[]
  update: (plan: { planId: string, version: number }) => void
}>()
