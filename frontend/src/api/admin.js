import request from '@/utils/request'

/**
 * 运营后台 —— 场次管理对应后端 SessionAdminController（/api/admin/session）
 *
 * ⚠️ 与旧版前端的差异（已按后端真实契约修正）：
 *   1. 路径是单数 `/admin/session/...`，动作在路径里：
 *      list / detail/{id} / create / update / DELETE /{id} / publish/{id} / offline/{id}。
 *   2. 更新是 `POST /admin/session/update` + 请求体带 `id`，不是 `PUT /{id}`。
 *   3. 分页参数是 `current` / `size`；返回数据在 `records`。
 *   4. 创建场次必须带 `ticketTypes`（至少 1 个），且时间字段是 4 个
 *      （startTime/endTime/saleStartTime/saleEndTime）。
 */

/** 场次分页列表（运营视角，含草稿/已下架） */
export const getAdminSessions = (params) => request.get('/admin/session/list', { params })

/** 场次详情（运营视角） */
export const getAdminSessionDetail = (sessionId) => request.get(`/admin/session/detail/${sessionId}`)

/**
 * 创建场次。
 * @param {object} data SessionCreateDTO：
 *        { title, category, venueName, address?, coverUrl?,
 *          startTime, endTime, saleStartTime, saleEndTime,
 *          perUserLimit, ruleJson?, ticketTypes: [{ name, code?, priceCent, totalStock, ticketKind, specJson? }] }
 * @returns {Promise<string>} 新建场次 ID
 */
export const createSession = (data) => request.post('/admin/session/create', data)

/** 更新场次（请求体必须含 id；可选 version 做乐观锁） */
export const updateSession = (data) => request.post('/admin/session/update', data)

/** 删除场次（仅草稿等未开始状态允许） */
export const deleteSession = (sessionId) => request.delete(`/admin/session/${sessionId}`)

/** 发布场次（草稿 → 待发布/已发布） */
export const publishSession = (sessionId) => request.post(`/admin/session/publish/${sessionId}`)

/** 下架场次（可带原因，写入审计日志） */
export const offlineSession = (sessionId, reason = '运营手动下架') =>
  request.post(`/admin/session/offline/${sessionId}`, null, { params: { reason } })

/* ==========================================================================================
 * 数据看板 —— 对应后端 DashboardController（/api/admin/dashboard）
 *
 * ⚠️ 这三个接口读的是**预聚合表** t_daily_stat，由后端定时任务（默认 5 分钟）汇总刷新，
 *    所以数据最长滞后 5 分钟；刚下的单不会立刻出现在看板上，这是设计如此，不是 Bug。
 * ========================================================================================== */

/** 顶部统计卡片：{ totalUsers, totalOrders, totalRevenue(元), aiChats } */
export const getDashboardStats = () => request.get('/admin/dashboard/stats')

/** 近 N 日订单趋势：[{ date, count, revenue(元) }]，缺失日期后端会补 0 */
export const getDailyOrders = (days = 7) => request.get('/admin/dashboard/daily-orders', { params: { days } })

/** 热门场次 TOP5（按最近 30 天下单量）：[{ sessionId, title, orderCount }] */
export const getTopSessions = () => request.get('/admin/dashboard/top-sessions')

/* ==========================================================================================
 * 知识库文档管理 —— 对应后端 AdminAiDocumentController（/api/admin/ai）
 * 上传复用 /api/ai/chat/document/upload（见 api/ai.js），此处只做查询与删除。
 * ========================================================================================== */

/** 文档列表（可按状态筛选）：状态 0待处理 10解析中 20向量化中 30已生效 40失败 50已下线 */
export const getAdminDocuments = (status) =>
  request.get('/admin/ai/documents', { params: status != null ? { status } : undefined })

/** 删除文档（后端会同时清理向量库与分块，不可恢复） */
export const deleteDocument = (id) => request.delete(`/admin/ai/documents/${id}`)