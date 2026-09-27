# 流式输出的前端实现（SSE / Fetch Stream）

## 一、为什么需要流式输出？

### 1.1 传统请求的问题

```
用户提问："体检要带什么材料？"
    │
    ▼
浏览器等待 3~5 秒
    │
    ▼
一次性返回完整答案（500 字）
    │
    ▼
用户感受：「卡顿了？」→「怎么还没反应？」→「哦，出来了」
```

**问题：**
- 用户看不到任何进度，以为系统卡死了
- 长时间白屏体验极差
- 大段文字一次性出现，阅读压力大

### 1.2 流式输出的优势

```
用户提问："体检要带什么材料？"
    │
    ▼
100ms 后："体检" 出现
300ms 后："体检需要携带" 出现
500ms 后："体检需要携带以下材料" 出现
1s 后：完整答案逐步显示完成

用户感受：「系统正在思考」→「已经有内容了」→「自然流畅」
```

**优势：**
- 即时反馈：100ms 内就能看到第一个字
- 心理预期：用户知道"系统在工作"
- 自然阅读：文字逐字出现，像真人打字

---

## 二、SSE（Server-Sent Events）原理

### 2.1 SSE 是什么？

SSE 是一种**服务器向浏览器推送实时数据**的技术。

```
传统 HTTP 请求：
  浏览器 ──请求──▶ 服务器
  浏览器 ◀─响应── 服务器（一次性，连接关闭）

SSE：
  浏览器 ──建立连接──▶ 服务器
  浏览器 ◀──数据1──── 服务器
  浏览器 ◀──数据2──── 服务器
  浏览器 ◀──数据3──── 服务器（保持连接，持续推送）
```

### 2.2 SSE 数据格式

```
HTTP/1.1 200 OK
Content-Type: text/event-stream
Cache-Control: no-cache
Connection: keep-alive

data: {"content":"体检"}\n\n
data: {"content":"体检需要"}\n\n
data: {"content":"体检需要携带"}\n\n
data: [DONE]\n\n
```

**格式说明：**
- 每行以 `data:` 开头
- 空行（`\n\n`）表示一条消息结束
- `[DONE]` 表示流结束

### 2.3 为什么不用 WebSocket？

| 特性 | SSE | WebSocket |
|------|-----|-----------|
| 通信方向 | 单向（服务器 → 客户端） | 双向 |
| 协议 | 基于 HTTP | 独立协议（ws://） |
| 重连 | 自动 | 需手动实现 |
| 防火墙 | 友好（80/443 端口） | 可能被封 |
| 适用场景 | **服务端推送** | 实时双向通信（聊天室、游戏） |

**AI 问答适合 SSE：** 只有服务端需要推送数据，客户端只需发送一次问题。

---

## 三、前端实现方式

### 3.1 方式一：EventSource（原生 SSE API）

```javascript
// 最简单的 SSE 实现
const eventSource = new EventSource('/api/ai/chat/stream?question=xxx')

eventSource.onmessage = (event) => {
  const data = JSON.parse(event.data)
  console.log('收到:', data.content)
}

eventSource.onerror = (error) => {
  console.error('SSE 错误:', error)
  eventSource.close()
}
```

**局限：**
- 不支持 POST 请求（只能 GET）
- 不支持自定义请求头（无法传 Token）

### 3.2 方式二：fetch + ReadableStream（推荐）

```javascript
// 本项目的实现方式
async function streamAsk(question, onMessage, onError, onComplete) {
  const response = await fetch('/api/ai/chat/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Authorization': 'Bearer ' + token,
      'Accept': 'text/event-stream'
    },
    body: JSON.stringify({ question })
  })

  // 获取 ReadableStream 读取器
  const reader = response.body.getReader()
  const decoder = new TextDecoder()

  // 递归读取数据
  function read() {
    reader.read().then(({ done, value }) => {
      if (done) {
        onComplete()  // 流结束
        return
      }

      // 解码二进制数据
      const chunk = decoder.decode(value, { stream: true })

      // 解析 SSE 格式
      const lines = chunk.split('\n')
      for (const line of lines) {
        if (line.startsWith('data: ')) {
          const data = line.slice(6)  // 去掉 "data: "
          if (data === '[DONE]') {
            onComplete()
            return
          }
          const parsed = JSON.parse(data)
          onMessage(parsed)  // 回调：收到新内容
        }
      }

      read()  // 继续读取下一块
    }).catch(err => {
      onError(err)
    })
  }

  read()
}
```

**为什么用 fetch 而非 EventSource？**
- 支持 POST 请求（需要传 JSON body）
- 支持自定义请求头（Authorization Token）
- 更灵活（可以处理各种响应格式）

---

## 四、本项目的流式输出实现

### 4.1 API 层（api/ai.js）

```javascript
export function streamAsk(question, onMessage, onError, onComplete) {
  fetch('/api/ai/chat/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Authorization': 'Bearer ' + token,
      'Accept': 'text/event-stream'
    },
    body: JSON.stringify({ question })
  })
  .then(response => {
    const reader = response.body.getReader()
    const decoder = new TextDecoder()

    function read() {
      reader.read().then(({ done, value }) => {
        if (done) { onComplete(); return }

        const chunk = decoder.decode(value, { stream: true })
        const lines = chunk.split('\n')

        for (const line of lines) {
          if (line.startsWith('data: ')) {
            const data = line.slice(6)
            if (data === '[DONE]') { onComplete(); return }
            try {
              const parsed = JSON.parse(data)
              onMessage(parsed)
            } catch {
              onMessage({ content: data })
            }
          }
        }
        read()
      }).catch(err => onError(err))
    }
    read()
  })
  .catch(err => onError(err))
}
```

### 4.2 组件层（AiChat.vue）

```vue
<script setup>
import { ref } from 'vue'
import { streamAsk } from '@/api/ai'

const messages = ref([])
const streaming = ref(false)
const streamingContent = ref('')

function sendMessage() {
  const text = inputMessage.value.trim()
  if (!text) return

  // 1. 添加用户消息到列表
  messages.value.push({ role: 'user', content: text })
  inputMessage.value = ''

  // 2. 开始流式输出
  streaming.value = true
  streamingContent.value = ''

  streamAsk(
    text,
    // onMessage：每次收到新内容
    (chunk) => {
      streamingContent.value += chunk.content || ''
      scrollToBottom()
    },
    // onError：发生错误
    (err) => {
      streaming.value = false
      messages.value.push({
        role: 'assistant',
        content: '抱歉，服务暂时不可用。'
      })
    },
    // onComplete：流结束
    () => {
      streaming.value = false
      // 将流式内容保存为正式消息
      messages.value.push({
        role: 'assistant',
        content: streamingContent.value
      })
      streamingContent.value = ''
    }
  )
}
</script>

<template>
  <div class="chat-list">
    <!-- 历史消息 -->
    <div v-for="msg in messages" :key="msg.id" :class="['message', msg.role]">
      {{ msg.content }}
    </div>

    <!-- 流式输出中的消息（带打字光标） -->
    <div v-if="streaming" class="message assistant">
      {{ streamingContent }}<span class="cursor">|</span>
    </div>
  </div>
</template>
```

### 4.3 打字光标动画

```css
.cursor {
  display: inline-block;
  animation: blink 1s infinite;
  color: #409EFF;
}

@keyframes blink {
  0%, 100% { opacity: 1; }
  50% { opacity: 0; }
}
```

---

## 五、流式输出的后端配合

### 5.1 Spring Boot 实现 SSE

```java
@PostMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public Flux<ServerSentEvent<String>> streamChat(@RequestBody ChatRequest request) {
    return aiChatService.streamAsk(request.getQuestion())
        .map(content -> ServerSentEvent.builder(content).build())
        .concatWith(Flux.just(
            ServerSentEvent.builder("[DONE]").build()
        ));
}
```

### 5.2 数据流流程

```
用户输入问题
    │
    ▼
前端：fetch('/api/ai/chat/stream', { body: { question } })
    │
    ▼
后端：接收请求 → 调用 LLM（智谱/DeepSeek/OpenAI）
    │
    ▼
LLM：逐字生成回答
    │
    ▼
后端：收到 "体" → 包装为 SSE 格式 → 推送给前端
后端：收到 "体检" → 包装为 SSE 格式 → 推送给前端
后端：收到 "体检需要" → 包装为 SSE 格式 → 推送给前端
...（直到生成完成）
    │
    ▼
后端：推送 [DONE] 标记
    │
    ▼
前端：收到 [DONE] → onComplete() → 保存完整消息
```

---

## 六、常见问题

### 6.1 为什么流式输出会卡顿？

**原因1：LLM 生成慢**
- 解决方案：设置合理的超时时间（30~60 秒）

**原因2：网络延迟**
- 解决方案：使用 CDN 加速、就近部署

**原因3：前端渲染阻塞**
- 解决方案：使用 `requestAnimationFrame` 优化渲染

### 6.2 如何取消正在进行的流？

```javascript
const controller = new AbortController()

fetch('/api/ai/chat/stream', {
  signal: controller.signal,  // 绑定取消信号
  // ...
})

// 用户点击"停止生成"
controller.abort()
```

### 6.3 如何处理换行和 Markdown？

```javascript
function renderMarkdown(text) {
  return text
    .replace(/\n/g, '<br>')           // 换行
    .replace(/\*\*(.+?)\*\*/g, '<b>$1</b>')  // 粗体
    .replace(/`(.+?)`/g, '<code>$1</code>')  // 代码
}
```
