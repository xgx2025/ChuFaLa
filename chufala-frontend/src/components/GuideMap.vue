<template>
  <section aria-label="路线地图" class="route-map">
    <div ref="container" v-show="points.length && !failed" class="map"></div>
    <p v-if="!points.length">当天暂无定位信息，请查看文字路线。</p>
    <p v-else-if="failed" role="status">地图暂不可用，仍可查看文字路线。
      <button @click="init">重试地图</button>
    </p>
    <p v-else-if="!ready" role="status">正在加载地图…</p>
    <button v-for="(stop, i) in stops" :key="stop.id" class="point" :aria-pressed="stop === active"
      @click="emit('select', stop)">
      <b>{{ i + 1 }}　{{ stop.name }}</b>{{ stop.position ? stop.visit?.start || stop.time : '暂无定位' }}
    </button>
  </section>
</template>

<script setup>
import { computed, ref, onMounted, onBeforeUnmount, watch, nextTick } from 'vue'
import { loadAMap } from '@/utils/amap-loader'

const props = defineProps({ stops: Array, active: Object })
const emit = defineEmits(['select'])
const points = computed(() => props.stops.filter(s => s.position?.length === 2 && s.position.every(Number.isFinite)))
const container = ref()
const ready = ref(false)
const failed = ref(false)
let map, timer, generation = 0
const markers = new Map()

function dispose() {
  generation++
  clearTimeout(timer)
  map?.destroy()
  map = undefined
  markers.clear()
  ready.value = false
}

function highlight() {
  for (const [stop, pin] of markers) pin.classList.toggle('selected', stop === props.active)
  if (markers.has(props.active)) map.setZoomAndCenter(14, props.active.position)
}

async function init() {
  dispose()
  failed.value = false
  if (!points.value.length) return
  const run = generation
  function fail() {
    if (generation !== run) return
    dispose()
    failed.value = true
  }
  timer = setTimeout(fail, 10000)
  try {
    await nextTick()
    const key = import.meta.env.VITE_AMAP_API_KEY
    if (!key && !window.AMap) return fail()
    const sdk = await loadAMap(key, ['AMap.ToolBar','AMap.Scale'])
    if (generation !== run) return
    map = new sdk.Map(container.value, { zoom: 12, center: points.value[0].position })
    map.on('complete', () => {
      if (generation !== run) return
      clearTimeout(timer)
      ready.value = true
    })
    if (sdk.Scale) map.addControl(new sdk.Scale())
    if (sdk.ToolBar) map.addControl(new sdk.ToolBar())
    const overlays = points.value.map(stop => {
      const pin = document.createElement('button')
      pin.className = 'guide-pin'
      pin.textContent = (props.stops.indexOf(stop) + 1) + ' · ' + stop.name
      const marker = new sdk.Marker({ position: stop.position, content: pin, anchor: 'bottom-center' })
      marker.on('click', () => emit('select', stop))
      pin.onkeydown = e => {
        if (e.key === 'Enter' || e.key === ' ') {
          e.preventDefault()
          emit('select', stop)
        }
      }
      markers.set(stop, pin)
      return marker
    })
    map.add(overlays)
    map.setFitView(overlays, true, [54, 70, 44, 70], 15)
    highlight()
  } catch { fail() }
}
watch(points, init)
watch(() => props.active, highlight)
onMounted(init)
onBeforeUnmount(dispose)
</script>

<style scoped>
.map { height: clamp(210px, 40dvh, 510px); border-radius: 12px; background:#eaf3f4; }
.map :deep(.guide-pin) { white-space:nowrap; background:#173b52; color:white; border:2px solid white; border-radius:14px 14px 14px 0; padding:7px 10px; cursor:pointer; }
.map :deep(.selected) { background:#326bfa; }
.point { width:100%; display:flex; justify-content:space-between; align-items:center; min-height:44px; border:none; border-bottom:1px solid #dce6e6; background:white; color:#39576a; cursor:pointer; }
.point[aria-pressed=true] { background:#e1f4ee; color:#145f65; }
</style>
