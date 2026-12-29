<template>
  <svg class="step-icon" :class="{ moving, pulse: kind && !['THINKING', 'KNOWLEDGE'].includes(kind) }"
    viewBox="0 0 20 20" aria-hidden="true">
    <template v-if="kind === 'THINKING' && active">
      <path class="hemisphere" d="M10 4.8A2.6 2.6 0 0 0 4.9 4a3 3 0 0 0-1.8 4.3 3 3 0 0 0 .6 5.1A3.2 3.2 0 0 0 10 15Z" />
      <path class="hemisphere" d="M10 4.8A2.6 2.6 0 0 1 15.1 4a3 3 0 0 1 1.8 4.3 3 3 0 0 1-.6 5.1A3.2 3.2 0 0 1 10 15" />
    </template>
    <template v-else-if="kind === 'KNOWLEDGE'">
      <circle cx="10" cy="10" r="8" />
      <ellipse class="meridian" cx="10" cy="10" rx="3.6" ry="8" />
      <path d="M2 10h16" />
    </template>
    <path v-else-if="kind === 'WEATHER'" d="M6 15a4 4 0 0 1-.4-8 5 5 0 0 1 9.6 1A3.5 3.5 0 0 1 15 15Z" />
    <path v-else-if="kind === 'ATTRACTIONS'"
      d="M10 18S4 12 4 8a6 6 0 1 1 12 0c0 4-6 10-6 10Zm2-10a2 2 0 1 1-4 0 2 2 0 0 1 4 0Z" />
    <path v-else-if="kind === 'HOTELS'" d="M2 17h16M4 17V3h12v14M7.5 6h1m3 0h1m-5 3h1m3 0h1M8 17v-4h4v4" />
    <path v-else-if="kind === 'ROOMS'" d="M2 5v11m16 0v-5a3 3 0 0 0-3-3h-5v4M2 12h16M2 9h5V7H2" />
    <path v-else-if="kind === 'TRIP'" d="M6 5a2 2 0 1 1-4 0 2 2 0 0 1 4 0h9a2.5 2.5 0 0 1 0 5H5a2.5 2.5 0 0 0 0 5h9a2 2 0 1 1 0 .01" />
    <path v-else-if="kind === 'CLOCK'" d="M18 10a8 8 0 1 1-16 0 8 8 0 0 1 16 0ZM10 5v5l3 2" />
    <path v-else-if="kind === 'PROFILE'" d="M13.5 6.5a3.5 3.5 0 1 1-7 0 3.5 3.5 0 0 1 7 0ZM3 17a7.5 5 0 0 1 14 0" />
    <path v-else-if="kind === 'ORDERS'" d="M4 2.5h12v15l-3-1.8-3 1.8-3-1.8-3 1.8ZM7 7h6m-6 4h4" />
    <path v-else-if="kind === 'QUOTE'" d="M3 3h8l7 7-8 8-7-7ZM8 7a1 1 0 1 1-2 0 1 1 0 0 1 2 0Z" />
    <circle v-else cx="10" cy="10" r="4.1" />
  </svg>
</template>

<script setup lang="ts">
import type { ChatStep } from '@/utils/chatProgress'

defineProps<{ kind?: ChatStep['kind'], active?: boolean, moving?: boolean }>()
</script>

<style scoped>
.step-icon {
  flex: none;
  width: 16px;
  height: 16px;
  fill: none;
  stroke: currentColor;
  stroke-width: 1.45;
  stroke-linecap: round;
  stroke-linejoin: round;
}
@media (prefers-reduced-motion: no-preference) {
  .moving.pulse { animation: pulse 1.45s ease-in-out infinite; }
  .moving .hemisphere { animation: pulse 1.9s ease-in-out infinite; }
  .moving .hemisphere + .hemisphere { animation-delay: .24s; }
  .moving .meridian { transform-origin: center; animation: turn 2.4s ease-in-out infinite; }
  @keyframes pulse { 0%, 100% { opacity: .6; } 38% { opacity: 1; } }
  @keyframes turn { 50% { transform: scaleX(.32); } }
}
</style>
