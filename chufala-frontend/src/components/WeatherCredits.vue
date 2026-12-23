<template>
  <span v-if="day?.temperature && day.weatherSource" class="weather-credits">
    <span>{{ day.weatherSource }}</span>
    <template v-for="item in day.weatherAttributions || []" :key="item">
      <a v-if="/^https:\/\//i.test(item)" :href="item" :title="item" target="_blank" rel="noopener noreferrer">数据来源</a>
      <span v-else>{{ item }}</span>
    </template>
  </span>
</template>

<script setup>
defineProps({ day: Object })
</script>

<style scoped>
.weather-credits { display: inline-flex; flex-wrap: wrap; gap: 6px; font-size: 12px; color: #526e81; overflow-wrap: anywhere; }
.weather-credits a { color: #176884; text-underline-offset: 3px; }
</style>
