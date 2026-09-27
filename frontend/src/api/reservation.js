import request from '@/utils/request'

/**
 * 预约主链路 —— 对应后端 ReservationController（/api/reservation）
 *
 * ⚠️ 与旧版前端的差异（已按后端真实契约修正）：
 *   1. 提交预约是**单票种**（ticketTypeId + quantity），不是购物车式的 items 数组；
 *      且 quantity 上限为 2（后端 @Max(BizConstants.MAX_QUANTITY_PER_ORDER)）。
 *   2. 提交预约必须带 `requestId` 幂等号（后端 @NotBlank），前端生成 UUID 传入。
 *   3. 详情/取消/支付都用**订单号 orderNo（字符串）**做路径参数，不是自增 id。
 *   4. 支付是两步：先 `createPayment` 拿 outTradeNo，再 `mockPaySuccess` 模拟回调。
 */

/** 生成幂等号（前端每次点击预约生成一次；重试要复用同一个，否则幂等失效） */
export function newRequestId() {
  if (globalThis.crypto?.randomUUID) return crypto.randomUUID().replace(/-/g, '')
  return `req${Date.now()}${Math.random().toString(36).slice(2, 10)}`
}

/**
 * 提交预约。
 * @param {{sessionId: (string|number), ticketTypeId: (string|number),
 *          quantity: number, requestId: string, remark?: string}} data
 * @returns {Promise<string>} 订单号 orderNo
 */
export const submitReservation = (data) => request.post('/reservation/submit', data)

/**
 * 我的预约（分页）。
 * @param {{current?: number, size?: number, status?: number}} params
 * @returns {Promise<{records: Array, total: number}>} records 为 ReservationOrderVO[]
 */
export const getMyOrders = (params) => request.get('/reservation/my', { params })

/** 订单详情（orderNo 为订单号字符串） */
export const getOrderDetail = (orderNo) => request.get(`/reservation/detail/${orderNo}`)

/** 取消预约（后端只允许「待支付」状态取消，CAS 保证幂等） */
export const cancelOrder = (orderNo) => request.post(`/reservation/cancel/${orderNo}`)

/**
 * 发起支付 → 返回 outTradeNo 支付流水号。
 * @param {string} orderNo 订单号
 * @param {number} [channel=3] 支付渠道（PayChannel 码）
 */
export const createPayment = (orderNo, channel = 3) =>
  request.post(`/reservation/pay/${orderNo}`, null, { params: { channel } })

/**
 * 模拟支付成功回调（生产环境由支付渠道异步回调，本地联调用它推进订单状态）。
 * @param {string} outTradeNo createPayment 返回的支付流水号
 */
export const mockPaySuccess = (outTradeNo) => request.post(`/reservation/mock-pay/${outTradeNo}`)

/** 加入候补队列（场次满员时可用） */
export const joinWaitlist = (sessionId, ticketTypeId) =>
  request.post('/reservation/waitlist/join', null, { params: { sessionId, ticketTypeId } })

/** 退出候补队列 */
export const quitWaitlist = (sessionId, ticketTypeId) =>
  request.post('/reservation/waitlist/quit', null, { params: { sessionId, ticketTypeId } })

/** 查询候补状态（含排队位次） */
export const getWaitlistStatus = (sessionId, ticketTypeId) =>
  request.get('/reservation/waitlist/status', { params: { sessionId, ticketTypeId } })