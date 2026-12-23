<template>
  <div
    v-click-outside="close"
    class="filter-menu"
    :class="{ 'filter-menu--sort': sort }"
    @keydown.esc.stop="dismiss"
    @focusout="onFocusOut"
  >
    <button
      ref="trigger" class="filter-toggle" type="button" :aria-expanded="open"
      :aria-label="title + (selected || sort ? '，' + summary : '')"
      :class="{ 'is-selected': selected }"
      @click="toggle"
    >
      <el-icon class="filter-icon"><component :is="icon" /></el-icon>
      <span class="filter-name">{{ sort || selected ? summary : title }}</span>
      <span class="short-name">{{ title }}{{ multiple && model.length ? ' ' + model.length : '' }}</span>
      <el-icon class="caret"><ArrowDown /></el-icon>
    </button>
    <Transition name="menu">
      <div v-if="open" ref="panel" class="options" role="group" :aria-label="title">
        <div v-if="multiple" class="options-hint">设施可多选，需同时满足</div>
        <button
          v-for="option in options" :key="option.value" type="button"
          :aria-pressed="isChecked(option.value)" class="option"
          @click="choose(option.value)"
        >
          {{ option.label }}
          <el-icon v-if="isChecked(option.value)"><Check /></el-icon>
        </button>
        <div v-if="multiple" class="options-footer">
          <button type="button" :disabled="!model.length" @click="model = []">清空设施</button>
          <button type="button" @click="dismiss">完成</button>
        </div>
      </div>
    </Transition>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, type Component } from 'vue'
import { ClickOutside as vClickOutside } from 'element-plus'
import { ArrowDown, Check } from '@element-plus/icons-vue'

const props = defineProps<{
  title: string
  icon: Component
  options: { value: string, label: string }[]
  sort?: boolean
}>()
const model = defineModel<string | string[]>({ required: true })
const open = ref(false)
const trigger = ref<HTMLButtonElement>()
const panel = ref<HTMLElement>()
const multiple = computed(() => Array.isArray(model.value))
const selected = computed(() => multiple.value ? model.value.length > 0 : model.value !== props.options[0]?.value)
const summary = computed(() => multiple.value
  ? `${props.title} ${model.value.length}`
  : props.options.find(opt => opt.value === model.value)?.label)
const isChecked = (value: string) => Array.isArray(model.value) ? model.value.includes(value) : model.value === value

async function toggle() {
  open.value = !open.value
  if (!open.value) return
  await nextTick()
  // 矮屏时让工具栏上移，给展开的选项留出可点击的空间。
  if (panel.value && panel.value.getBoundingClientRect().bottom > window.innerHeight - 12) {
    panel.value.scrollIntoView({ block: 'nearest' })
  }
}

function close() {
  open.value = false
}

function dismiss() {
  close()
  trigger.value?.focus({ preventScroll: true })
}

function onFocusOut(event: FocusEvent) {
  if (event.relatedTarget && !(event.currentTarget as HTMLElement).contains(event.relatedTarget as Node)) close()
}

function choose(value: string) {
  if (Array.isArray(model.value)) {
    model.value = isChecked(value) ? model.value.filter(item => item !== value) : [...model.value, value]
    return
  }
  model.value = !props.sort && isChecked(value) ? 'all' : value
  dismiss()
}
</script>

<style scoped>
.filter-menu { position: relative; }
.filter-menu--sort { margin-left: auto; }
button {
  border: 0;
  background: transparent;
  color: var(--c-ink-2);
  font: inherit;
  cursor: pointer;
}
.filter-toggle, .option, .options-footer {
  display: flex;
  align-items: center;
  justify-content: space-between;
}
.filter-toggle {
  height: 36px;
  padding: 0 13px;
  gap: 8px;
  border-radius: 9px;
  border: 1px solid var(--c-line);
  font-weight: 500;
  white-space: nowrap;
  transition: background .18s, border-color .18s;
}
.filter-icon { font-size: 16px; }
.caret { font-size: 12px; transition: transform .18s; }
[aria-expanded="true"] .caret { transform: rotate(180deg); }
.filter-menu--sort .filter-toggle { border-color: transparent; }
.filter-toggle:is(:hover, [aria-expanded="true"], .is-selected) {
  background: var(--c-primary-50);
  color: var(--c-primary-600);
  border-color: var(--c-primary-200);
}
.options {
  position: absolute;
  top: calc(100% + 9px);
  left: 0;
  width: 198px;
  padding: 6px;
  border-radius: 14px;
  border: 1px solid var(--c-line);
  background: white;
  box-shadow: 0 12px 36px #102a5324;
  max-height: min(360px, 100dvh - var(--header-h) - 90px);
  scroll-margin-bottom: 16px;
  overflow: auto;
  overscroll-behavior: contain;
  z-index: 1;
}
.filter-menu--sort .options { right: 0; left: auto; }
.option { width: 100%; height: 40px; padding: 0 12px; border-radius: 8px; }
.option:hover { background: var(--c-bg-sub); }
.option[aria-pressed="true"] { color: var(--c-primary-600); background: var(--c-primary-50); font-weight: 600; }
.options-hint { font-size: 12px; color: var(--c-ink-3); padding: 6px 12px; }
.options-footer { border-top: 1px solid var(--c-line); margin-top: 6px; padding: 6px 6px 0; }
.options-footer button { height: 36px; }
.options-footer button:disabled { color: var(--c-ink-4); cursor: default; }
.options-footer button:last-child { color: var(--c-primary-600); font-weight: 600; }
.menu-enter-active, .menu-leave-active { transition: opacity .14s, transform .14s; }
.menu-enter-from, .menu-leave-to { opacity: 0; transform: translateY(-4px); }
.short-name { display: none; }
@media (max-width: 900px) {
  .filter-name { display: none; }
  .short-name { display: inline; }
}
@media (max-width: 680px) {
  .filter-menu { flex: 1; }
  .filter-toggle, .filter-menu--sort .filter-toggle {
    justify-content: center;
    width: 100%;
    border-color: transparent;
    padding: 0;
    gap: 5px;
    height: 40px;
  }
  .filter-icon { display: none; }
  .filter-menu:nth-last-child(2) .options { left: auto; right: 0; }
}
</style>
