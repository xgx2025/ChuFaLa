<template>
  <div v-if="sources.length" class="weather-credits">
    <span>天气来源</span>
    <div>
      <div v-for="source in sources" :key="source.name" class="source">
        <span v-if="sources.length > 1">第 {{ source.days.join('、') }} 天</span>
        <span v-if="source.name">{{ source.name }}</span>
        <template v-for="item in source.attributions" :key="item">
          <a v-if="/^https:\/\//i.test(item)" :href="item" target="_blank" rel="noopener noreferrer">{{ item }}</a>
          <span v-else>{{ item }}</span>
        </template>
      </div>
    </div>
  </div>
</template>

<script setup>
import { computed } from 'vue'

const props = defineProps({ days: { type: Array, required: true } })

const sources = computed(() => {
  // 刷新天气可能只覆盖行程中的部分日期。
  const groups = new Map()
  for (const day of props.days) {
    const name = day.weatherSource
    const attributions = day.weatherAttributions || []
    if (!day.temperature || (!name && !attributions.length)) continue
    if (!groups.has(name)) groups.set(name, { name, days: [], attributions: new Set() })
    const group = groups.get(name)
    group.days.push(day.day)
    for (const item of attributions) {
      if (item && item !== name) group.attributions.add(item)
    }
  }
  return [...groups.values()]
})
</script>

<style scoped>
.weather-credits {
  display: grid;
  grid-template-columns: auto minmax(0, 1fr);
  gap: 12px;
  margin-top: 18px;
  padding-top: 12px;
  border-top: 1px solid var(--c-line, #dfe7ef);
  color: #526981;
  font-size: 12px;
  line-height: 1.75;
  overflow-wrap: anywhere;
}
.source { display: flex; flex-wrap: wrap; gap: 2px 10px; }
.source + .source { margin-top: 4px; }
.source a { color: #176884; text-decoration: underline; text-underline-offset: 3px; }
</style>
