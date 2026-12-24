<template>
  <div ref="root" class="model-picker" @keydown.esc="escape" @focusout="onFocusOut">
    <div v-if="withImages" class="image-mode" role="status">
      <el-icon><Picture /></el-icon>豆包识图
    </div>
    <template v-else>
      <button ref="trigger" class="trigger" type="button" :disabled="busy"
        :aria-label="'对话模型，当前为 ' + current.name" :aria-expanded="open" :aria-controls="open ? menuId : undefined"
        @click="open ? close() : show()" @keydown.down.prevent="show()" @keydown.up.prevent="show()">
        <span :key="current.id" class="current">
          <el-icon :class="current.id"><component :is="current.icon" /></el-icon>{{ current.name }}
        </span>
        <el-icon class="caret"><ArrowUp /></el-icon>
      </button>
      <Transition name="picker">
        <section v-if="open" :id="menuId" class="choices" aria-label="选择对话模型">
          <header>
            <strong>对话模型</strong>
            <span>从下一条文字消息开始使用</span>
          </header>
          <div ref="options" role="group" aria-label="文字模型" @keydown.down.prevent="cycle(1)" @keydown.up.prevent="cycle(-1)">
            <button v-for="option in models" :key="option.id" type="button" class="option"
              :disabled="option.id === 'deepseek' && !premium" :aria-pressed="current.id === option.id"
              @click="select(option.id)">
              <span class="mark" :class="option.id"><el-icon><component :is="option.icon" /></el-icon></span>
              <span class="copy">
                <b>{{ option.name }}<small v-if="option.id === 'qwen'">默认</small></b>
                <span>{{ option.description }}</span>
              </span>
              <el-icon v-if="current.id === option.id" class="checked"><Check /></el-icon>
              <span v-else-if="!premium" class="lock"><el-icon><Lock /></el-icon>会员</span>
            </button>
          </div>
          <footer v-if="!premium">高级会员可使用 DeepSeek
            <RouterLink to="/my/subscription" @click="close()">了解会员</RouterLink>
          </footer>
        </section>
      </Transition>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, ref, useId, watch } from 'vue'
import { ArrowUp, ChatDotRound, Check, Connection, Lock, Picture } from '@element-plus/icons-vue'

const models = [
  { id: 'qwen', name: 'Qwen', icon: ChatDotRound, description: '问景点、交通和住宿' },
  { id: 'deepseek', name: 'DeepSeek', icon: Connection, description: '比较路线，权衡预算' }
] as const
type Model = typeof models[number]['id']
const selected = defineModel<Model>({ required: true })
const props = defineProps<{ premium: boolean, busy: boolean, withImages: boolean }>()
const current = computed(() => selected.value === 'deepseek' && props.premium ? models[1] : models[0])
const menuId = useId()
const root = ref<HTMLElement>()
const trigger = ref<HTMLButtonElement>()
const options = ref<HTMLElement>()
const open = ref(false)

function show() {
  if (props.busy || props.withImages) return
  open.value = true
  nextTick(() => options.value?.querySelector<HTMLButtonElement>('[aria-pressed="true"]')?.focus({ preventScroll: true }))
}
function close(restoreFocus = false) {
  open.value = false
  if (restoreFocus) trigger.value?.focus({ preventScroll: true })
}
function select(id: Model) {
  if (props.busy || (id === 'deepseek' && !props.premium)) return
  selected.value = id
  close(true)
}
function cycle(step: number) {
  const buttons = Array.from(options.value?.querySelectorAll<HTMLButtonElement>('button:enabled') ?? [])
  const at = buttons.findIndex(el => el === document.activeElement)
  buttons[(at + buttons.length + step) % buttons.length]?.focus()
}
function escape(event: KeyboardEvent) {
  if (!open.value) return
  event.stopPropagation()
  close(true)
}
function onFocusOut(event: FocusEvent) {
  if (event.relatedTarget && !root.value?.contains(event.relatedTarget as Node)) close()
}
watch(open, (visible, _, onCleanup) => {
  if (!visible) return
  function outside(event: PointerEvent) {
    if (!root.value?.contains(event.target as Node)) close()
  }
  document.addEventListener('pointerdown', outside, true)
  onCleanup(() => document.removeEventListener('pointerdown', outside, true))
})
watch(() => [props.busy, props.withImages, props.premium], () => close())
</script>

<style scoped>
.model-picker { display: flex; color: #173552; font: 13px/1.4 var(--font-sans); }
button {
  display: flex; align-items: center; border: none; padding: 0; color: inherit; background: none;
  font: inherit; cursor: pointer; transition: background-color .18s, box-shadow .18s;
}
.trigger, .image-mode {
  display: inline-flex; align-items: center; min-height: 30px; padding: 0 8px; gap: 5px;
  background: #f2f6fb; border-radius: 9px; font-weight: 600; white-space: nowrap;
}
.trigger { position: relative; }
/* 保留与相邻上传按钮等高的点击范围。 */
.trigger::before { content: ''; position: absolute; inset: -5px 0; }
.trigger:disabled { cursor: wait; }
.trigger[aria-expanded=true], .trigger:enabled:hover { background: #e8f1ff; color: #174daa; }
.current { display: inline-flex; align-items: center; gap: 5px; animation: switch-model .24s var(--ease-out); }
.current .el-icon, .image-mode .el-icon { font-size: 15px; }
.qwen { color: #087c75; }
.deepseek { color: #245cde; }
.caret { font-size: 11px; color: #597290; transition: transform .24s var(--ease-out); }
.trigger[aria-expanded=true] .caret { transform: rotate(180deg); }
.image-mode { background: #e8f1ff; color: #2253b5; }
.choices {
  position: absolute; z-index: 4; bottom: calc(100% + 8px); left: 0; width: min(100%, 288px); padding: 6px;
  border: 1px solid #dce5f0; border-radius: 14px; background: white; overflow: auto;
  max-height: max(135px, calc(86dvh - 260px)); overscroll-behavior: contain;
  box-shadow: 0 6px 24px #112e561a, 0 2px 5px #1f3f740a; transform-origin: 18% 100%;
}
header, footer { display: flex; align-items: center; justify-content: space-between; gap: 6px; padding: 5px 8px 7px; }
header span, footer, .copy > span { color: #58708b; font-size: 12px; }
.option { width: 100%; padding: 7px 8px; text-align: left; gap: 9px; border-radius: 9px; }
.option + .option { margin-top: 2px; }
.option:enabled:hover { background: #f4f7fb; }
.option[aria-pressed=true] { background: #eff5ff; box-shadow: inset 0 0 0 1px #dceaff; }
.option:disabled { cursor: default; color: #546881; }
.option:focus-visible { outline: 2px solid #4c83ed; outline-offset: -2px; }
.mark, .checked { display: grid; place-items: center; flex: none; }
.mark { height: 30px; width: 30px; font-size: 17px; border-radius: 9px; }
.mark.qwen { background: #d6f3ed; }
.mark.deepseek { background: #dfeaff; }
.copy { flex: 1; min-width: 0; }
.copy b { display: flex; gap: 6px; align-items: center; font-size: 14px; }
.copy small { font: 500 11px/1.4 var(--font-sans); background: #ddf2ed; color: #11685f; border-radius: 4px; padding: 0 4px; }
.checked { background: #245fe4; color: white; font-size: 12px; width: 17px; height: 17px; border-radius: 50%; }
.lock { display: flex; align-items: center; gap: 3px; color: #915410; background: #fff3dc; border-radius: 5px; padding: 2px 5px; font-size: 12px; }
footer { margin-top: 4px; border-top: 1px solid #e8edf5; padding-block: 3px 0; }
footer a { display: inline-flex; align-items: center; min-height: 32px; color: #2059ce; font-weight: 600; text-decoration: none; }
footer a:hover { text-decoration: underline; }
.picker-enter-active, .picker-leave-active { transition: transform .24s var(--ease-out), opacity .17s; }
.picker-leave-active { pointer-events: none; transition-duration: .14s; }
.picker-enter-from, .picker-leave-to { transform: translateY(10px) scale(.97); opacity: 0; }
@keyframes switch-model { from { transform: translateY(3px); opacity: .5; } }
@media (max-width: 350px) {
  .current .el-icon { display: none; }
}
@media (max-height: 500px) {
  .choices { bottom: 52px; max-height: calc(86dvh - 95px); }
}
</style>
