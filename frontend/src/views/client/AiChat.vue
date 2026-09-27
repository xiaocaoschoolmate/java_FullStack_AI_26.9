<template>
  <div class="ai-chat-page">
    <div class="chat-container">
      <!-- 消息列表 -->
      <div ref="chatListRef" class="chat-list">
        <div v-for="(msg, idx) in messages" :key="idx" :class="['message', msg.role]">
          <div class="message-avatar">
            <el-avatar v-if="msg.role === 'assistant'" :size="36" :icon="ChatDotRound" class="ai-avatar" />
            <el-avatar v-else :size="36" :src="userStore.userInfo?.avatar" class="user-avatar">
              {{ userStore.displayName?.charAt(0) }}
            </el-avatar>
          </div>
          <div class="message-content">
            <div class="message-bubble" v-html="renderMarkdown(msg.content)" />
            <div v-if="msg.role === 'assistant' && msg.references?.length" class="message-refs">
              <el-divider content-position="left">参考资料</el-divider>
              <div v-for="ref in msg.references" :key="ref.sectionPath" class="ref-item">
                <el-link type="primary" :underline="false">{{ ref.sectionPath }}</el-link>
                <p class="ref-snippet">{{ ref.snippet }}</p>
              </div>
            </div>
          </div>
        </div>

        <!-- 流式输出中的 AI 消息 -->
        <div v-if="streaming" class="message assistant">
          <div class="message-avatar">
            <el-avatar :size="36" :icon="ChatDotRound" class="ai-avatar" />
          </div>
          <div class="message-content">
            <div class="message-bubble">
              <span v-html="renderMarkdown(streamingContent)" />
              <span class="typing-cursor">|</span>
            </div>
          </div>
        </div>
      </div>

      <!-- 输入区 -->
      <div class="chat-input-area">
        <div class="input-tools">
          <el-tooltip content="上传知识文档">
            <el-button :icon="Document" circle size="small" @click="openUpload" />
          </el-tooltip>
          <el-tooltip content="清空对话">
            <el-button :icon="Delete" circle size="small" @click="clearChat" />
          </el-tooltip>
        </div>
        <div class="input-box">
          <el-input
            v-model="inputMessage"
            type="textarea"
            :rows="2"
            placeholder="请输入您的问题，AI 客服将为您解答..."
            resize="none"
            @keydown.enter.prevent="sendMessage"
          />
          <el-button
            type="primary"
            :icon="Promotion"
            :loading="sending"
            :disabled="!inputMessage.trim()"
            @click="sendMessage"
          >发送</el-button>
        </div>
      </div>
    </div>

    <!-- 上传文档弹窗 -->
    <el-dialog v-model="showUpload" title="上传知识文档" width="500px">
      <el-upload
        drag
        action="/api/ai/chat/document/upload"
        :headers="uploadHeaders"
        :on-success="onUploadSuccess"
        :on-error="onUploadError"
        accept=".md,.pdf,.doc,.docx,.txt"
      >
        <el-icon class="el-icon--upload"><UploadFilled /></el-icon>
        <div class="el-upload__text">拖拽文件到此处或 <em>点击上传</em></div>
        <template #tip>
          <div class="el-upload__tip">支持 .md .pdf .doc .docx .txt，单个文件不超过 50MB</div>
        </template>
      </el-upload>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, nextTick, computed } from 'vue'
import { ElMessage } from 'element-plus'
import { ChatDotRound, Document, Delete, Promotion, UploadFilled } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { streamAsk, askQuestion } from '@/api/ai'

const userStore = useUserStore()
const messages = ref([
  {
    role: 'assistant',
    content: '您好！我是智预约 AI 客服，可以帮您解答预约相关问题。请问有什么可以帮您？',
    references: []
  }
])
const inputMessage = ref('')
const sending = ref(false)
const streaming = ref(false)
const streamingContent = ref('')
const chatListRef = ref(null)
const showUpload = ref(false)

const uploadHeaders = computed(() => ({
  Authorization: userStore.token ? `Bearer ${userStore.token}` : ''
}))

function sendMessage() {
  const text = inputMessage.value.trim()
  if (!text || sending.value) return

  // 添加用户消息
  messages.value.push({ role: 'user', content: text })
  inputMessage.value = ''
  scrollToBottom()

  // 开始流式输出
  streaming.value = true
  streamingContent.value = ''
  sending.value = true

  streamAsk(
    text,
    (chunk) => {
      // 收到流式数据
      streamingContent.value += chunk.content || ''
      scrollToBottom()
    },
    (err) => {
      // 错误处理
      streaming.value = false
      sending.value = false
      messages.value.push({
        role: 'assistant',
        content: '抱歉，服务暂时不可用，请稍后重试。',
        references: []
      })
      ElMessage.error(err.message || '请求失败')
      scrollToBottom()
    },
    () => {
      // 流结束
      streaming.value = false
      sending.value = false
      messages.value.push({
        role: 'assistant',
        content: streamingContent.value,
        references: []
      })
      streamingContent.value = ''
      scrollToBottom()
    }
  )
}

async function sendMessageHttp() {
  // 非流式备用方案
  const text = inputMessage.value.trim()
  if (!text || sending.value) return

  messages.value.push({ role: 'user', content: text })
  inputMessage.value = ''
  sending.value = true
  scrollToBottom()

  try {
    const res = await askQuestion({ question: text })
    messages.value.push({
      role: 'assistant',
      content: res.answer || '抱歉，暂时没有找到相关答案。',
      references: res.references || []
    })
  } catch (e) {
    messages.value.push({
      role: 'assistant',
      content: '抱歉，服务暂时不可用，请稍后重试。',
      references: []
    })
  } finally {
    sending.value = false
    scrollToBottom()
  }
}

function clearChat() {
  messages.value = [{
    role: 'assistant',
    content: '您好！我是智预约 AI 客服，可以帮您解答预约相关问题。请问有什么可以帮您？',
    references: []
  }]
}

function scrollToBottom() {
  nextTick(() => {
    const el = chatListRef.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

function renderMarkdown(text) {
  if (!text) return ''
  // 简单的 Markdown 渲染（换行、粗体、代码块）
  return text
    .replace(/\n/g, '<br>')
    .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
    .replace(/`(.+?)`/g, '<code>$1</code>')
}

function openUpload() {
  // ⚠️ 后端 /ai/chat/document/upload 不在 JWT 白名单里，必须登录后才能调用
  if (!userStore.isLoggedIn) {
    ElMessage.warning('请先登录后再上传知识文档')
    return
  }
  showUpload.value = true
}

/**
 * el-upload 的 on-success 拿到的是**原始响应体**（Result 结构），
 * 不走 axios 拦截器，所以这里必须自己判断 code === 0，否则业务失败也会提示「上传成功」。
 */
function onUploadSuccess(res) {
  if (res?.code === 0) {
    ElMessage.success('文档上传成功，正在后台解析（向量化完成后即可被检索）')
    showUpload.value = false
    return
  }
  ElMessage.error('上传失败：' + (res?.message || '未知错误'))
}

function onUploadError(err) {
  let msg = err?.message || '未知错误'
  try {
    // el-upload 的错误对象里 message 常常是一段 JSON 字符串
    const parsed = JSON.parse(err.message)
    msg = parsed.message || msg
  } catch {
    // 保持原始 message
  }
  ElMessage.error('上传失败：' + msg)
}
</script>

<style scoped lang="scss">
.ai-chat-page {
  height: calc(100vh - 140px);
  .chat-container {
    display: flex; flex-direction: column; height: 100%;
    background: #fff; border-radius: 12px; box-shadow: 0 2px 12px rgba(0,0,0,0.06);
    .chat-list {
      flex: 1; overflow-y: auto; padding: 20px;
      .message {
        display: flex; gap: 12px; margin-bottom: 20px;
        &.user { flex-direction: row-reverse; }
        .message-avatar {
          .ai-avatar { background: #409EFF; }
          .user-avatar { background: #67c23a; }
        }
        .message-content {
          max-width: 70%;
          .message-bubble {
            padding: 12px 16px; border-radius: 12px; line-height: 1.6; font-size: 14px;
            background: #f4f4f5; color: #303133;
            .typing-cursor {
              display: inline-block; animation: blink 1s infinite; color: #409EFF; font-weight: 700;
            }
          }
          .message-refs {
            margin-top: 8px; padding: 8px 12px; background: #f5f7fa; border-radius: 8px;
            .ref-item {
              margin-bottom: 8px;
              .ref-snippet { font-size: 12px; color: #909399; margin-top: 2px; }
            }
          }
        }
        &.user .message-bubble { background: #409EFF; color: #fff; }
      }
    }
    .chat-input-area {
      border-top: 1px solid #ebeef5; padding: 16px 20px;
      .input-tools {
        display: flex; gap: 8px; margin-bottom: 8px;
      }
      .input-box {
        display: flex; gap: 12px;
        .el-textarea { flex: 1; }
      }
    }
  }
}

@keyframes blink {
  0%, 100% { opacity: 1; }
  50% { opacity: 0; }
}
</style>
