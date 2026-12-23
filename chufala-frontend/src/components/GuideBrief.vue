<template>
  <section>
    <label>说说你的旅行想法
      <textarea rows="4" v-model="source" maxlength="8000" placeholder="2030-04-01 去杭州三天，2 人，预算五千，喜欢美食" />
    </label>
    <div v-if="voiceReady" class="voice">
      <button @click="dictate"><el-icon><Microphone /></el-icon>{{ listening ? '停止听写' : '本机中文听写' }}</button>
      <small>点击后使用麦克风，录音仅在本机识别。</small>
    </div>
    <div class="imports">
      <label class="file">
        <el-icon><Document /></el-icon>导入文字攻略
        <input type="file" accept=".txt,.md,text/plain,text/markdown" @change="readText" />
      </label>
      <button @click="$emit('image')"><el-icon><Picture /></el-icon>用顾问识别图片</button>
    </div>
    <small>文字支持 TXT 和 Markdown，仅在本机提取。选择图片后会上传，发送给顾问后可从回复中提取需求。</small>
    <p v-if="error" role="alert">{{ error }}</p>
    <template v-if="source.trim()">
      <h3>核对识别结果</h3>
      <dl>
        <div v-for="key in Object.keys(labels)" :key="key">
          <dt>{{ labels[key] }}</dt><dd :class="{ pending: brief[key] == null }">{{ brief[key] ?? '待确认' }}</dd>
        </div>
        <div class="tags">
          <dt>兴趣标签</dt><dd :class="{ pending: !brief.preferences.length }">{{ brief.preferences.join('、') || '待确认' }}</dd>
        </div>
      </dl>
      <p v-if="!brief.startDate">哪天出发？请填写完整年月日，节日、周末不会自动推算。</p>
      <p v-if="brief.note">{{ brief.note }}</p>
      <small>未识别的字段沿用表单原值，仍可修改。</small>
      <button class="fill" :disabled="!found" @click="$emit('apply', brief)">填入表单并核对</button>
    </template>
  </section>
</template>

<script setup>
import { ref, computed, onMounted, onBeforeUnmount } from 'vue'
import { Document, Microphone, Picture } from '@element-plus/icons-vue'
import { parseBrief } from '@/utils/tripBrief'
const props = defineProps({ initial:String })
defineEmits(['apply', 'image'])
const source = ref(props.initial || '')
const error = ref('')
const voiceReady = ref(false)
const listening = ref(false)
const Recognition = window.SpeechRecognition || window.webkitSpeechRecognition
const language = 'zh-CN'
let recognition
onMounted(async () => {
  if (!window.isSecureContext || !Recognition?.available || !('processLocally' in Recognition.prototype)) return
  try {
    const state = await Recognition.available({ langs:[language], processLocally:true })
    voiceReady.value = state === 'available'
  } catch { /* 无本机语言包或权限策略不允许时隐藏。 */ }
})
function cancelVoice() {
  const previous = recognition
  recognition = undefined
  listening.value = false
  previous?.abort()
}
onBeforeUnmount(cancelVoice)
function dictate() {
  if (listening.value) return cancelVoice()
  if (!voiceReady.value) return
  error.value = ''
  try {
    const local = new Recognition()
    local.lang = language
    local.processLocally = true
    if (local.processLocally !== true) {
      voiceReady.value = false
      return
    }
    recognition = local
    local.onresult = event => {
      if (recognition !== local) return
      const words = event.results[0]?.[0]?.transcript
      if (words) source.value = [source.value, words].filter(Boolean).join('，').slice(0, 8000)
    }
    local.onerror = event => {
      if (recognition !== local) return
      recognition = undefined
      listening.value = false
      if (event.error === 'language-not-supported') voiceReady.value = false
      error.value = '本机听写未完成，请检查麦克风权限或直接输入文字。'
    }
    local.onend = () => {
      if (recognition === local) {
        recognition = undefined
        listening.value = false
      }
    }
    listening.value = true
    local.start()
  } catch {
    cancelVoice()
    error.value = '无法启动本机听写，请直接输入文字。'
  }
}
const labels = { destination:'目的地', startDate:'出发日期', days:'天数', people:'人数', budget:'总预算', pace:'节奏' }
const brief = computed(() => parseBrief(source.value))
const found = computed(() => Object.keys(labels).some(key => brief.value[key] != null) || brief.value.preferences.length)
async function readText(event) {
  const file = event.target.files?.[0]
  if (!file) return
  event.target.value = ''
  error.value = ''
  try {
    if (file.size > 32000 || !/\.(txt|md)$/i.test(file.name)) throw new Error()
    const text = await file.text()
    if (text.length > 8000 || text.includes('�')) throw new Error()
    source.value = text
  } catch { error.value = '请用不超过 8000 字的 UTF-8 文字文件，或粘贴关键内容。' }
}
</script>

<style scoped>
section { color: #183555; font-size: 14px; line-height: 1.65; }
label, h3 { font-size: 16px; font-weight: 600; }
textarea {
  display: block;
  resize: vertical;
  width: 100%;
  font: 400 15px/1.65 var(--font-sans);
  margin: 12px 0;
  padding: 14px;
  background: #f7faff;
  border: 1px solid #d9e4f2;
  border-radius: 14px;
  color: inherit;
}
textarea:focus, .file:focus-within { outline: 2px solid #548bff; }
.voice { margin-bottom: 10px; }
.imports { display: flex; gap: 8px; }
.file, button {
  flex: auto;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  gap: 5px;
  border: none;
  border-radius: 11px;
  background: #ecf3ff;
  color: #174ebd;
  padding: 8px;
  min-height: 44px;
  font: 550 14px var(--font-sans);
  cursor: pointer;
}
.file { position: relative; overflow: hidden; }
.file input { cursor: pointer; position: absolute; inset: 0; opacity: 0; width: 100%; }
button:disabled { opacity: .5; cursor: not-allowed; }
p, small { display: block; font-size: 13px; margin: 10px 0; color: #546b86; }
[role=alert], .pending { color: #975011; }
h3 { margin: 24px 0 10px; }
dl { display: grid; grid-template-columns: repeat(2,minmax(0,1fr)); gap: 8px; margin: 0; }
dl div { background: #f5f8fc; border-radius: 12px; padding: 10px 12px; }
dt { color: #60748c; font-size: 12px; }
dd { margin: 0; font-weight: 550; }
.tags { grid-column: 1 / -1; }
.fill { width: 100%; background: var(--c-primary-600); color: white; }
@media(max-width: 380px) {
  .file, button { font-size: 12px; padding: 6px; }
}
</style>
