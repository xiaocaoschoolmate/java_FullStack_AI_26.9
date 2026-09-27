import request from '@/utils/request'

/**
 * AI 客服 —— 对应后端 AiChatController（/api/ai/chat）
 *
 * ⚠️ 与旧版前端的差异（已按后端真实契约修正）：
 *   1. 流式接口路径是 `/ai/chat/ask/stream`（旧版写的 `/ai/chat/stream` 不存在）。
 *   2. 流式接口**不在 JWT 白名单**里（只放行了 `/ask`），所以必须带 Authorization 头。
 *   3. 后端流式返回的是**纯文本分片**，不是 JSON；
 *      经 Spring 的 SSE writer 包装为 `data:<分片>`，解析见下方 streamAsk。
 *   4. 后端没有「文档列表 / 文档状态」接口（前端 B 端页面暂不可用，见 README 缺口 #4）。
 */

/** 非流式问答（后端白名单放行，游客也能问） */
export const askQuestion = (data) => request.post('/ai/chat/ask', data)

/** 上传知识库文档（multipart，字段名必须是 file；title 可选） */
export const uploadDocument = (formData, title) =>
  request.post('/ai/chat/document/upload', formData, {
    headers: { 'Content-Type': 'multipart/form-data' },
    params: title ? { title } : undefined
  })

/** 重建某个文档的向量（文档内容变更后调用） */
export const rebuildDocument = (docId) => request.post(`/ai/chat/document/rebuild/${docId}`)

/** 问答反馈（messageId 来自非流式响应的 messageId；注意后端目前只记录日志未落库） */
export const submitFeedback = (messageId, useful) =>
  request.post(`/ai/chat/feedback/${messageId}`, null, { params: { useful } })

/**
 * SSE 流式问答。
 *
 * <p>为什么用原生 fetch 而不是 axios：axios 的 XHR 适配器拿不到「增量读取」能力，
 * 必须等整个响应结束才回调，SSE 就退化成了普通请求。</p>
 *
 * @param {string}   question    用户问题（后端限制 500 字）
 * @param {Function} onMessage   每收到一个文本分片回调：onMessage({ content })
 * @param {Function} onError     出错回调
 * @param {Function} onComplete  流结束回调
 * @param {number}   [chatSessionId] 多轮会话 ID（后端目前未落库会话，可省略）
 */
export function streamAsk(question, onMessage, onError, onComplete, chatSessionId) {
  // ⚠️ token 存在 localStorage 的 'token' 键（见 stores/user.js），
  //    旧版代码读的是 'user' 键，导致始终取不到 token → 401
  const token = localStorage.getItem('token') || ''

  fetch('/api/ai/chat/ask/stream', {
    method: 'POST',
    headers: {
      'Content-Type': 'application/json',
      'Accept': 'text/event-stream',
      ...(token ? { Authorization: `Bearer ${token}` } : {})
    },
    body: JSON.stringify({ question, chatSessionId, stream: true })
  })
    .then(response => {
      if (!response.ok) {
        throw new Error(response.status === 401 ? '请先登录后再使用流式问答' : `HTTP ${response.status}`)
      }
      const reader = response.body.getReader()
      const decoder = new TextDecoder()
      let buffer = ''

      function read() {
        reader.read().then(({ done, value }) => {
          if (done) {
            if (buffer) flushLine(buffer)
            onComplete?.()
            return
          }
          buffer += decoder.decode(value, { stream: true })
          // SSE 以空行分隔事件；按行处理，最后一段可能不完整，留在 buffer 里
          const lines = buffer.split('\n')
          buffer = lines.pop() ?? ''
          lines.forEach(flushLine)
          read()
        }).catch(err => onError?.(err))
      }

      function flushLine(line) {
        if (!line || !line.startsWith('data:')) return
        // ⚠️ Spring 输出的是 `data:xxx`（冒号后无空格），旧版只匹配 `data: ` 会漏掉所有分片
        let payload = line.slice(5)
        if (payload.startsWith(' ')) payload = payload.slice(1)
        if (payload === '[DONE]') {
          onComplete?.()
          return
        }
        onMessage?.({ content: payload })
      }

      read()
    })
    .catch(err => onError?.(err))
}