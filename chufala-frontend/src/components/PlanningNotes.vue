<template>
  <section v-if="planning" class="notes">
    <strong>时间与费用依据</strong>
    <div v-for="range in planning.ranges" :key="range.category">
      {{ range.category }} ¥{{ range.low }}–{{ range.high }} · {{ range.source }}
    </div>
    <div v-for="note in planning.notes" :key="note">{{ note }}</div>
  </section>
</template>

<script setup lang="ts">
defineProps<{ planning?: { notes: string[], ranges: { category:string, low:number, high:number, source:string }[] } | null }>()
</script>

<style scoped>
.notes { background:#f3f6f9; color:#42576c; padding:14px; border-radius:10px; margin:14px 0; font-size:13px; line-height:1.65; }
.notes div { margin-top:6px; }
</style>
