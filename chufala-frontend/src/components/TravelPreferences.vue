<script setup lang="ts">
import { computed, ref } from 'vue'
import {
  getPreferences, authorizePreferences, updatePreferences, revokePreferences,
  travelTags, type TravelSettings
} from '@/api/agent'

defineProps<{ hasCurrent: boolean }>()
const revision = defineModel<string>('revision', { required: true })
const saved = ref<TravelSettings>()
const draft = ref<string[]>([])
const consent = ref(false)
const busy = ref(false)
const failed = ref(false)
const notice = ref('')
const confirm = ref<'clear' | 'revoke'>()
const changed = computed(() => draft.value.length !== saved.value?.tags.length ||
  draft.value.some(tag => !saved.value?.tags.includes(tag)))

async function perform(action: 'load' | 'save' | 'clear' | 'revoke') {
  if (busy.value) return
  busy.value = true
  failed.value = false
  notice.value = ''
  confirm.value = undefined
  revision.value = ''
  try {
    const current = saved.value
    let result: TravelSettings
    if (action === 'load') {
      result = (await getPreferences()).data
    } else if (action === 'revoke') {
      await revokePreferences()
      result = { authorized: false, tags: [], revision: null }
      notice.value = '已撤回授权并删除长期偏好。'
    } else if (current?.authorized && current.revision) {
      result = (await updatePreferences(current.revision, action === 'clear' ? [] : draft.value)).data
      notice.value = action === 'clear' ? '已清除标签，仍保留授权。' : '已更新长期偏好。'
    } else {
      if (!consent.value || action !== 'save') return
      result = (await authorizePreferences(draft.value)).data
      notice.value = '已授权并保存。'
    }
    if (typeof result?.authorized !== 'boolean' || !Array.isArray(result.tags) ||
        result.tags.some(tag => !travelTags.includes(tag)) ||
        (result.authorized && !result.revision)) throw new Error()
    saved.value = result
    draft.value = [...result.tags]
    consent.value = false
  } catch {
    saved.value = undefined
    draft.value = []
    consent.value = false
    failed.value = true
    notice.value = '无法确认当前设置，请重新读取。仍可按本次选择规划。'
  } finally {
    busy.value = false
  }
}

function onToggle(event: Event) {
  if ((event.target as HTMLDetailsElement).open && !revision.value) void perform('load')
}
</script>

<template>
  <details class="travel-settings" @toggle="onToggle">
    <summary>长期偏好<span v-if="revision">本次已启用</span></summary>
    <div aria-live="polite">
      <p v-if="busy">正在同步偏好…</p>
      <p v-else-if="notice" :class="{ issue: failed }">{{ notice }}</p>
    </div>
    <button v-if="failed" type="button" @click="perform('load')">重新读取</button>
    <fieldset v-if="saved" :disabled="busy">
      <legend>{{ saved.authorized ? '已授权' : '未授权' }} · {{ saved.tags.join('、') || '未保存标签' }}</legend>
      <p>只保存你勾选的兴趣。选择本次使用，或在未关联行程的文字聊天中发送“按我的偏好推荐景点”，才会把标签交给模型。已有行程和对话仍保留。</p>
      <div class="tag-grid">
        <label v-for="tag in travelTags" :key="tag">
          <input v-model="draft" type="checkbox" :value="tag" @change="revision = ''; notice = ''; confirm = undefined" />
          {{ tag }}
        </label>
      </div>
      <label v-if="!saved.authorized" class="permission">
        <input v-model="consent" type="checkbox" />
        同意将所选标签保存到我的账号
      </label>
      <template v-if="!confirm">
        <div class="row">
          <button type="button" class="primary"
            :disabled="!draft.length || !changed || (!saved.authorized && !consent)" @click="perform('save')">
            {{ saved.authorized ? '保存修改' : '授权并保存' }}
          </button>
          <button v-if="saved.authorized && saved.tags.length" type="button" @click="confirm = 'clear'">清除标签</button>
          <button v-if="saved.authorized" class="danger" type="button" @click="confirm = 'revoke'">撤回授权</button>
        </div>
        <template v-if="saved.tags.length && saved.revision">
          <p v-if="hasCurrent">本次选择优先。取消上方旅行偏好后，可在这里使用已保存标签。</p>
          <label v-else-if="!changed" class="permission">
            <input v-model="revision" type="checkbox" :true-value="saved.revision" false-value="" />
            本次使用已保存标签，随行程保存
          </label>
        </template>
      </template>
      <template v-else>
        <p>{{ confirm === 'clear' ? '清除已保存标签，保留授权？' : '撤回授权并删除全部长期偏好？' }}</p>
        <div class="row">
          <button type="button" class="danger" @click="perform(confirm)">{{ confirm === 'clear' ? '确认清除' : '确认撤回' }}</button>
          <button type="button" @click="confirm = undefined">取消</button>
        </div>
      </template>
    </fieldset>
  </details>
</template>

<style scoped>
.travel-settings {
  margin: -4px 0 16px;
  padding: 12px 14px;
  border-radius: 10px;
  background: #f1f7fa;
  color: #274c64;
  font-size: 13px;
  line-height: 1.65;
}
summary { cursor: pointer; font-size: 14px; font-weight: 600; }
summary span { float: right; color: #246c5a; font-size: 12px; }
fieldset { min-width: 0; padding: 0; margin: 10px 0 0; border: 0; }
legend { font-weight: 600; padding: 0; color: #236854; }
p { margin: 8px 0; color: #415c70; }
.tag-grid { display: grid; grid-template-columns: repeat(2, minmax(0, 1fr)); gap: 4px; }
label, .row { display: flex; align-items: center; gap: 6px; min-height: 34px; }
label, button, input { cursor: pointer; }
input { accent-color: #1d6389; margin: 0; width: 16px; height: 16px; flex-shrink: 0; }
.permission { margin-top: 8px; border-top: 1px solid #d4e4ec; padding-top: 8px; }
.row { flex-wrap: wrap; margin-top: 9px; }
button { background: white; border: 1px solid #c4dbe6; color: #1d5777; border-radius: 7px; font: inherit; padding: 6px 9px; }
button.primary { background: #1d6389; border-color: #1d6389; color: white; }
button.danger, .issue { color: #98432d; }
button:disabled { opacity: .5; cursor: default; }
button:hover:not(:disabled) { border-color: #22688e; box-shadow: 0 2px 6px #22496018; }
</style>
