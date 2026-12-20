<template>
  <div class="smart-assistant">
    <!-- Chat Window -->
    <transition name="fade">
      <div v-if="isOpen" class="chat-window">
        <div class="chat-header">
          <div class="header-title">
            <span class="robot-icon-small">🤖</span>
            <span>智能助手</span>
          </div>
          <span class="close-btn" @click="toggleChat">×</span>
        </div>
        <div class="chat-messages" ref="messagesContainer">
          <div v-for="(msg, index) in messages" :key="index" :class="['message', msg.type]">
            <div 
              v-if="msg.type === 'assistant'" 
              class="message-content markdown-body" 
              :class="{ 'streaming-cursor': isStreaming && index === messages.length - 1 }"
              v-html="renderMarkdown(msg.content)"
            ></div>
            <div v-else class="message-content">{{ msg.content }}</div>
            <ReplyDetails v-if="msg.type === 'assistant'" :reply="msg" :active="msg.id === active ? active : undefined" />
          </div>
          <div v-if="isTyping" class="message assistant typing">
            <span></span><span></span><span></span>
          </div>
        </div>
        
        <label v-if="activeTrip" class="trip-link">
          <input v-model="referenceTrip" type="checkbox" />
          引用{{ activeTrip.destination }}行程 · 第 {{ activeTrip.baseVersion }} 版
        </label>
        <!-- Quick Replies -->
        <div class="quick-replies">
          <div 
            v-for="(reply, index) in quickReplies" 
            :key="index" 
            class="reply-tag"
            @click="handleQuickReply(reply)"
          >
            {{ reply }}
          </div>
        </div>

        <div class="chat-input">
          <input 
            v-model="inputMessage" 
            @keyup.enter="sendMessage" 
            placeholder="请输入您的问题..."
            type="text"
          />
          <button @click="sendMessage" :disabled="!inputMessage.trim() || isTyping || isStreaming">发送</button>
        </div>
      </div>
    </transition>

    <!-- Floating Button -->
    <div class="floating-btn" @click="toggleChat" :class="{ 'is-open': isOpen }">
      <!-- User provided SVG -->
      <svg t="1766575889723" class="icon" viewBox="0 0 1024 1024" version="1.1" xmlns="http://www.w3.org/2000/svg" p-id="12399" width="40" height="40">
        <path d="M512 38.641509a96.603774 96.603774 0 0 1 28.981132 188.763774V386.415094h-57.962264v-159.009811A96.642415 96.642415 0 0 1 512 38.641509z" fill="#333C50" p-id="12400"></path>
        <path d="M164.226415 463.698113a154.566038 154.566038 0 0 1 154.566038-154.566038h386.415094a154.566038 154.566038 0 0 1 154.566038 154.566038v347.773585a154.566038 154.566038 0 0 1-154.566038 154.566038h-386.415094a154.566038 154.566038 0 0 1-154.566038-154.566038V463.698113z" fill="#64EDAC" p-id="12401"></path>
        <path d="M589.476226 712.433509a28.981132 28.981132 0 0 1 38.525585 43.297812L608.603774 734.188679a2292.388226 2292.388226 0 0 1 19.359396 21.561963l-0.057962 0.057962-0.115925 0.096604-0.25117 0.193207-0.618264 0.579623a106.070943 106.070943 0 0 1-8.153358 6.066717c-5.255245 3.535698-12.751698 7.998792-22.412076 12.365283-19.494642 8.771623-47.683623 17.040906-84.354415 17.040905-36.690113 0-64.859774-8.269283-84.335094-17.040905a150.798491 150.798491 0 0 1-22.450717-12.365283 106.070943 106.070943 0 0 1-8.134038-6.086038l-0.637585-0.540981-0.231849-0.212528-0.115925-0.096604-0.057962-0.057962S395.998189 755.731321 415.396226 734.188679l-19.398037 21.542642a29.000453 29.000453 0 0 1 38.641509-43.181887v-0.038642l-0.115924-0.077283-0.057963-0.077283 0.367095 0.309132c0.463698 0.386415 1.410415 1.101283 2.801509 2.02868 2.801509 1.893434 7.399849 4.675623 13.795019 7.535094 12.732377 5.738264 32.845283 11.959547 60.570566 11.959547 27.705962 0 47.838189-6.221283 60.570566-11.940226 6.375849-2.898113 11.01283-5.660981 13.775698-7.535095 1.410415-0.966038 2.337811-1.680906 2.82083-2.048l0.347774-0.309132-0.038642 0.077283zM898.415094 483.018868a96.603774 96.603774 0 0 1 96.603774 96.603774v115.924528a96.603774 96.603774 0 0 1-96.603774 96.603773V483.018868zM125.584906 792.150943a96.603774 96.603774 0 0 1-96.603774-96.603773v-115.924528a96.603774 96.603774 0 0 1 96.603774-96.603774v309.132075z" fill="#333C50" p-id="12402"></path>
        <path d="M338.113208 579.622642a57.962264 38.641509 90 1 0 77.283018 0 57.962264 38.641509 90 1 0-77.283018 0Z" fill="#333C50" p-id="12403"></path>
        <path d="M608.603774 579.622642a57.962264 38.641509 90 1 0 77.283018 0 57.962264 38.641509 90 1 0-77.283018 0Z" fill="#333C50" p-id="12404"></path>
      </svg>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, nextTick, onMounted, watch } from 'vue';
import MarkdownIt from 'markdown-it';
import DOMPurify from 'dompurify';
import { getChatMessagesService, sendChatStream } from '@/api/agent';
import ReplyDetails from '@/components/ReplyDetails.vue';
import { useChatReply } from '@/utils/useChatReply';
import { activeTrip } from '@/utils/activeTrip';
import { parseProposal, restoreDrafts, type AssistantReply } from '@/utils/chatStream';

const md = new MarkdownIt({
  html: true,
  linkify: true,
  typographer: true,
  breaks: true
});

const renderMarkdown = (content: string) => {
  if (!content) return '';
  
  // 优化：自动补全未闭合的代码块，防止流式输出时样式错乱
  let processedContent = content;
  const codeBlockCount = (content.match(/```/g) || []).length;
  if (codeBlockCount % 2 !== 0) {
    processedContent += '\n```';
  }
  
  const html = md.render(processedContent);
  return DOMPurify.sanitize(html);
};

const referenceTrip = ref(false);
watch(() => activeTrip.value?.planId, () => { referenceTrip.value = false });
const isOpen = ref(false);
const inputMessage = ref('');
type Message = AssistantReply & { type: string, id?: string }
const messages = ref<Message[]>([
  { type: 'assistant', content: '你好！查资料可以问“查资料 杭州雷峰塔历史”。已在行程定制中授权？试试“按我的偏好推荐景点”。' }
]);
const isTyping = ref(false);
const isStreaming = ref(false);
const messagesContainer = ref<HTMLElement | null>(null);

const quickReplies = [
  '机票查询',
  '酒店预订',
  '热门景点',
  '旅游套餐',
  '智能规划',
  '我的订单',
  '联系客服'
];

const toggleChat = () => {
  isOpen.value = !isOpen.value;
  if (isOpen.value) {
    scrollToBottom();
  }
};

const scrollToBottom = () => {
  nextTick(() => {
    if (messagesContainer.value) {
      messagesContainer.value.scrollTop = messagesContainer.value.scrollHeight;
    }
  });
};

const conversationId = ref<string | null>(null);

const { active, savedSession, consume } = useChatReply('chufala:widget-chat-task', scrollToBottom);

const processMessage = async (text: string) => {
  if (isTyping.value || isStreaming.value) return;
  messages.value.push({ type: 'user', content: text });
  messages.value.push({ type: 'assistant', content: '' });
  const index = messages.value.length - 1;
  scrollToBottom();
  isTyping.value = true;
  try {
    const response = await sendChatStream({
      ...(referenceTrip.value && activeTrip.value ? { planId: activeTrip.value.planId,
        baseVersion: activeTrip.value.baseVersion, lockedIds: activeTrip.value.lockedIds } : {}),
      message: text, conversationId: conversationId.value, model: 'qwen'
    });
    if (!response.ok) throw new Error(`HTTP ${response.status}`);
    const nextConversationId = response.headers.get('X-Conversation-Id');
    const messageId = response.headers.get('X-Message-Id');
    if (!nextConversationId || !messageId) throw new Error('聊天响应缺少会话标识');
    conversationId.value = nextConversationId;
    const reply = messages.value[index]!;
    reply.id = messageId;
    isTyping.value = false;
    isStreaming.value = true;
    await consume({ conversationId: nextConversationId, messageId }, reply, response);
  } catch (error) {
    messages.value[index]!.content = error instanceof Error && /HTTP (429|503)/.test(error.message)
      ? '服务繁忙，请稍后重试' : '暂时无法回复，请稍后再试。';
    messages.value[index]!.generationStatus = 'FAILED';
  } finally {
    isTyping.value = false;
    isStreaming.value = false;
  }
};

onMounted(async () => {
  const saved = savedSession();
  if (!saved.conversationId) return;
  isStreaming.value = true;
  try {
    const result = await getChatMessagesService(saved.conversationId);
    conversationId.value = saved.conversationId;
    messages.value = result.data.map((msg: Message & { role: string }) => ({
      type: msg.role, content: msg.content || '', id: msg.id, generationStatus: msg.generationStatus,
      proposal: parseProposal(msg.proposal), drafts: restoreDrafts(msg.drafts)
    }));
    const reply = messages.value.find(msg => msg.id === saved.messageId);
    if (reply && saved.messageId) {
      await consume({ conversationId: saved.conversationId, messageId: saved.messageId }, reply);
    }
  } catch {
    messages.value.push({ type: 'assistant', content: '无法恢复会话，请刷新后重试。' });
  } finally {
    isStreaming.value = false;
    scrollToBottom();
  }
});

const sendMessage = () => {
  const text = inputMessage.value.trim();
  if (!text || isStreaming.value || isTyping.value) return;

  inputMessage.value = '';
  processMessage(text);
};

const handleQuickReply = (text: string) => {
  processMessage(text);
};
</script>

<style scoped>
.trip-link { display:flex; gap:6px; align-items:center; font-size:13px; padding:4px 14px; color:#334758; }
.smart-assistant {
  position: fixed;
  bottom: 30px;
  right: 30px;
  z-index: 1000;
  font-family: 'PingFang SC', 'Microsoft YaHei', sans-serif;
}

.floating-btn {
  width: 60px;
  height: 60px;
  background-color: #fff;
  border-radius: 50%;
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.15);
  display: flex;
  align-items: center;
  justify-content: center;
  cursor: pointer;
  transition: transform 0.3s ease, box-shadow 0.3s ease;
}

.floating-btn:hover {
  transform: scale(1.1);
  box-shadow: 0 6px 16px rgba(0, 0, 0, 0.2);
}

.floating-btn.is-open {
  transform: rotate(90deg);
}

.chat-window {
  position: absolute;
  bottom: 80px;
  right: 0;
  width: min(350px, calc(100vw - 44px));
  height: min(500px, calc(100dvh - 130px));
  background-color: #fff;
  border-radius: 12px;
  box-shadow: 0 5px 20px rgba(0, 0, 0, 0.15);
  display: flex;
  flex-direction: column;
  overflow: hidden;
  border: 1px solid var(--c-line);
}

.chat-header {
  background: linear-gradient(135deg, var(--c-success) 0%, var(--c-primary-500) 100%);
  color: #fff;
  padding: 15px;
  display: flex;
  justify-content: space-between;
  align-items: center;
  font-weight: bold;
}

.header-title {
  display: flex;
  align-items: center;
  gap: 8px;
}

.close-btn {
  cursor: pointer;
  font-size: var(--fs-h3);
  opacity: 0.8;
}

.close-btn:hover {
  opacity: 1;
}

.chat-messages {
  flex: 1;
  padding: 15px;
  overflow-y: auto;
  background-color: var(--c-bg-sub);
  display: flex;
  flex-direction: column;
  gap: 10px;
}

.message {
  max-width: 94%;
  padding: 10px 14px;
  border-radius: 12px;
  font-size: var(--fs-body);
  line-height: 1.5;
  word-wrap: break-word;
}

.message.assistant {
  align-self: flex-start;
  background-color: #fff;
  border: 1px solid var(--c-line);
  color: var(--c-ink-2);
  border-bottom-left-radius: 2px;
}

.message.user {
  align-self: flex-end;
  background-color: var(--c-primary-500);
  color: #fff;
  border-bottom-right-radius: 2px;
}

.typing {
  display: flex;
  align-items: center;
  min-height: 24px;
}

.typing span {
  display: inline-block;
  width: 6px;
  height: 6px;
  background-color: var(--c-ink-4);
  border-radius: 50%;
  animation: typing 1.4s infinite ease-in-out both;
  margin: 0 3px;
}

.typing span:nth-child(1) { animation-delay: -0.32s; }
.typing span:nth-child(2) { animation-delay: -0.16s; }

@keyframes typing {
  0%, 80%, 100% { transform: translateY(0); }
  40% { transform: translateY(-6px); }
}

/* Streaming Cursor */
.streaming-cursor::after {
  content: '';
  display: inline-block;
  width: 6px;
  height: 14px;
  background-color: var(--c-success);
  margin-left: 2px;
  vertical-align: middle;
  animation: blink 1s step-end infinite;
  border-radius: 1px;
}

.streaming-cursor :deep(p:last-child) {
  display: inline;
}

@keyframes blink {
  0%, 100% { opacity: 1; }
  50% { opacity: 0; }
}

.chat-input {
  padding: 10px;
  border-top: 1px solid var(--c-line);
  display: flex;
  gap: 10px;
  background-color: #fff;
}

.chat-input input {
  min-width: 0;
  flex: 1;
  padding: 8px 12px;
  border: 1px solid var(--c-ink-4);
  border-radius: 20px;
  outline: none;
  font-size: var(--fs-body);
}

.chat-input input:focus {
  border-color: var(--c-primary-500);
}

.chat-input button {
  padding: 8px 16px;
  background-color: var(--c-primary-500);
  color: #fff;
  border: none;
  border-radius: 20px;
  cursor: pointer;
  font-size: var(--fs-body);
  transition: background-color 0.2s;
}

.chat-input button:disabled {
  background-color: var(--c-ink-4);
  cursor: not-allowed;
}

.chat-input button:not(:disabled):hover {
  background-color: var(--c-primary-600);
}

/* Transition */
.fade-enter-active,
.fade-leave-active {
  transition: opacity 0.3s ease, transform 0.3s ease;
}

.fade-enter-from,
.fade-leave-to {
  opacity: 0;
  transform: translateY(20px) scale(0.95);
}

.quick-replies {
  padding: 10px 15px;
  display: flex;
  gap: 8px;
  overflow-x: auto;
  white-space: nowrap;
  background-color: #fff;
  border-top: 1px solid var(--c-bg-sub);
  /* Hide scrollbar */
  scrollbar-width: none; /* Firefox */
  -ms-overflow-style: none;  /* IE 10+ */
}

.quick-replies::-webkit-scrollbar { 
  display: none;  /* Chrome Safari */
}

.reply-tag {
  padding: 6px 12px;
  background-color: var(--c-bg-sub);
  color: var(--c-ink-2);
  border-radius: 16px;
  font-size: var(--fs-caption);
  cursor: pointer;
  transition: color 0.2s, background-color 0.2s;
  flex-shrink: 0;
  border: 1px solid transparent;
}

.reply-tag:hover {
  background-color: var(--c-primary-100);
  color: var(--c-primary-700);
  border-color: var(--c-primary-200);
}

/* Markdown Styles */
:deep(.markdown-body) {
  font-size: var(--fs-body);
  line-height: 1.5;
  color: var(--c-ink-2);
}

:deep(.markdown-body p) {
  margin-bottom: 8px;
}

:deep(.markdown-body p:last-child) {
  margin-bottom: 0;
}

:deep(.markdown-body h1),
:deep(.markdown-body h2),
:deep(.markdown-body h3),
:deep(.markdown-body h4) {
  margin-top: 12px;
  margin-bottom: 6px;
  font-weight: 600;
  line-height: 1.25;
}

:deep(.markdown-body ul),
:deep(.markdown-body ol) {
  padding-left: 18px;
  margin-bottom: 8px;
}

:deep(.markdown-body li) {
  margin-bottom: 2px;
}

:deep(.markdown-body strong) {
  font-weight: 600;
  color: var(--c-ink);
}

:deep(.markdown-body code) {
  padding: 0.2em 0.4em;
  margin: 0;
  font-size: 85%;
  background-color: rgba(27,31,35,0.05);
  border-radius: 3px;
  font-family: monospace;
}

:deep(.markdown-body pre) {
  padding: 10px;
  overflow: auto;
  font-size: 85%;
  line-height: 1.45;
  background-color: var(--c-bg-sub);
  border-radius: 3px;
  margin-bottom: 8px;
}

:deep(.markdown-body pre code) {
  padding: 0;
  margin: 0;
  font-size: 100%;
  word-break: normal;
  white-space: pre;
  background: transparent;
  border: 0;
}

:deep(.markdown-body blockquote) {
  padding: 0 1em;
  color: var(--c-ink-3);
  border-left: 0.25em solid var(--c-line);
  margin: 0 0 8px 0;
}

:deep(.markdown-body a) {
  color: var(--c-primary-600);
  text-decoration: none;
}

:deep(.markdown-body a:hover) {
  text-decoration: underline;
}
</style>
