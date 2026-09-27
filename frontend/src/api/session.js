import request from '@/utils/request'

/**
 * 场次查询 —— 对应后端 SessionController（/api/session）
 *
 * ⚠️ 与旧版前端的差异（已按后端真实契约修正）：
 *   1. 分页参数是 `current` / `size`（后端 PageQuery 字段），不是 `page` / `size`。
 *   2. 返回体是 PageResult，数据在 `records` 字段，不是 `list`。
 *   3. 后端没有 `/{id}/stock` 接口：余票随场次详情一起返回（ticketTypes[].remainingStock）。
 */

/**
 * 场次列表（分页，未登录可访问）。
 * @param {{current?: number, size?: number, category?: number}} params
 *        category：1体检 2疫苗 3景区 4考场 5政务 6餐饮（不传为全部）
 * @returns {Promise<{records: Array, total: number, current: number, size: number, pages: number}>}
 */
export const getSessionList = (params) => request.get('/session/list', { params })

/**
 * 场次详情（含票种列表与实时余票，未登录可访问）。
 * @param {string|number} sessionId 场次 ID（后端 Long，前端按字符串处理防精度丢失）
 * @returns {Promise<object>} SessionVO：id/sessionNo/title/coverUrl/category/venueName/address/
 *          startTime/endTime/saleStartTime/saleEndTime/totalStock/remainingStock/perUserLimit/
 *          status/statusDesc/countdownToSale/canReserve/cannotReserveReason/ticketTypes[]
 */
export const getSessionDetail = (sessionId) => request.get(`/session/detail/${sessionId}`)