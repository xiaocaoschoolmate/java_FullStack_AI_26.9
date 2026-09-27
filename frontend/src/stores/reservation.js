import { defineStore } from 'pinia'
import { ref, computed } from 'vue'

/**
 * 预约状态管理
 *
 * 用途：
 *   - 管理用户的预约流程状态（选择场次 → 填写信息 → 支付）
 *   - 缓存余票数据，减少重复请求
 *   - 管理倒计时计时器
 */
export const useReservationStore = defineStore('reservation', () => {
  // ========== State ==========
  // 当前选中的场次
  const selectedSession = ref(null)
  // 选中的票种及数量
  const selectedTickets = ref([])
  // 场次余票缓存 { sessionId: { ticketTypeId: count, ... } }
  const stockCache = ref({})
  // 倒计时剩余秒数
  const countdownSeconds = ref(0)
  // 倒计时定时器 ID
  let countdownTimer = null

  // ========== Getters ==========
  const totalPrice = computed(() => {
    return selectedTickets.value.reduce((sum, t) => sum + (t.price * t.quantity), 0)
  })

  const totalCount = computed(() => {
    return selectedTickets.value.reduce((sum, t) => sum + t.quantity, 0)
  })

  const isCountingDown = computed(() => countdownSeconds.value > 0)

  // ========== Actions ==========
  function selectSession(session) {
    selectedSession.value = session
    selectedTickets.value = []
  }

  function addTicket(ticketType, quantity = 1) {
    const existing = selectedTickets.value.find(t => t.id === ticketType.id)
    if (existing) {
      existing.quantity += quantity
    } else {
      selectedTickets.value.push({ ...ticketType, quantity })
    }
  }

  function removeTicket(ticketTypeId) {
    const idx = selectedTickets.value.findIndex(t => t.id === ticketTypeId)
    if (idx > -1) {
      selectedTickets.value.splice(idx, 1)
    }
  }

  function updateStock(sessionId, stock) {
    stockCache.value[sessionId] = stock
  }

  function getStock(sessionId, ticketTypeId) {
    return stockCache.value[sessionId]?.[ticketTypeId] ?? 0
  }

  function startCountdown(seconds) {
    clearCountdown()
    countdownSeconds.value = seconds
    countdownTimer = setInterval(() => {
      countdownSeconds.value--
      if (countdownSeconds.value <= 0) {
        clearCountdown()
      }
    }, 1000)
  }

  function clearCountdown() {
    if (countdownTimer) {
      clearInterval(countdownTimer)
      countdownTimer = null
    }
    countdownSeconds.value = 0
  }

  function reset() {
    selectedSession.value = null
    selectedTickets.value = []
    clearCountdown()
  }

  return {
    selectedSession,
    selectedTickets,
    stockCache,
    countdownSeconds,
    totalPrice,
    totalCount,
    isCountingDown,
    selectSession,
    addTicket,
    removeTicket,
    updateStock,
    getStock,
    startCountdown,
    clearCountdown,
    reset
  }
})
