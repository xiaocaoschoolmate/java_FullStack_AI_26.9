<template>
  <div v-if="session" class="session-detail">
    <el-page-header @back="$router.back()" title="返回列表" />

    <el-card class="detail-card">
      <div class="detail-header">
        <el-image :src="session.coverUrl" fit="cover" class="detail-cover">
          <template #error><div class="cover-placeholder">暂无图片</div></template>
        </el-image>
        <div class="detail-info">
          <h1>{{ session.title }}</h1>
          <p class="detail-desc">{{ session.venueName }}<span v-if="session.address"> · {{ session.address }}</span></p>
          <div class="detail-meta">
            <span><el-icon><Clock /></el-icon> {{ formatDate(session.startTime) }}</span>
            <span><el-icon><Location /></el-icon> {{ session.venueName || '待定' }}</span>
            <span><el-icon><User /></el-icon> 余票 {{ session.remainingStock ?? 0 }} / {{ session.totalStock ?? 0 }}</span>
            <el-tag :type="statusType(session.status)" size="small">{{ session.statusDesc || session.status }}</el-tag>
          </div>

          <!-- 倒计时：countdownToSale 由后端下发（秒），避免前端时间与服务器不一致 -->
          <div v-if="countdownText" class="countdown-box">
            <el-icon><Timer /></el-icon>
            <span class="countdown-label">距离开抢还有</span>
            <span class="countdown-time">{{ countdownText }}</span>
          </div>
          <el-alert
            v-else-if="session.canReserve === false"
            :title="session.cannotReserveReason || '当前场次不可预约'"
            type="warning"
            :closable="false"
            show-icon
          />
        </div>
      </div>
    </el-card>

    <!-- 票种选择 -->
    <el-card class="ticket-card">
      <template #header>
        <span>选择票种</span>
        <span class="header-hint">每单限一个票种、最多 2 张（后端约束）</span>
      </template>

      <div v-for="ticket in ticketTypes" :key="ticket.id" class="ticket-item">
        <div class="ticket-info">
          <span class="ticket-name">{{ ticket.name }}</span>
          <span class="ticket-price">¥{{ ticket.priceYuan }}</span>
          <el-tag :type="stockOf(ticket) > 0 ? 'success' : 'danger'" size="small">
            剩余 {{ stockOf(ticket) }} 张
          </el-tag>
        </div>
        <el-input-number
          v-model="quantityMap[ticket.id]"
          :min="0"
          :max="Math.min(stockOf(ticket), session.perUserLimit || 2, 2)"
          :disabled="stockOf(ticket) <= 0 || ticket.available === false"
          @change="onQuantityChange(ticket)"
        />
      </div>

      <div class="ticket-summary">
        <div class="summary-info">
          <span>已选 {{ totalCount }} 张票</span>
          <span class="total-price">合计：¥{{ totalPrice }}</span>
        </div>
        <el-button
          type="primary"
          size="large"
          :disabled="totalCount === 0 || !canBook"
          :loading="submitting"
          @click="submitOrder"
        >
          {{ canBook ? '立即预约' : '暂不可预约' }}
        </el-button>
      </div>
    </el-card>
  </div>
</template>

<script setup>
import { ref, computed, onMounted, onUnmounted } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { ElMessage } from 'element-plus'
import { getSessionDetail } from '@/api/session'
import { submitReservation, newRequestId } from '@/api/reservation'
import { useReservationStore } from '@/stores/reservation'
import { useUserStore } from '@/stores/user'
import dayjs from 'dayjs'

const route = useRoute()
const router = useRouter()
const reservationStore = useReservationStore()
const userStore = useUserStore()

const session = ref(null)
const ticketTypes = ref([])
const quantityMap = ref({})
const submitting = ref(false)
const countdownText = ref('')
let countdownTimer = null

const totalCount = computed(() =>
  Object.values(quantityMap.value).reduce((s, q) => s + (q || 0), 0)
)

const totalPrice = computed(() => {
  let sum = 0
  for (const t of ticketTypes.value) {
    const q = quantityMap.value[t.id] || 0
    if (q > 0) sum += Number(t.priceYuan || 0) * q
  }
  return sum.toFixed(2)
})

const canBook = computed(() => session.value?.canReserve === true && !countdownText.value)

function stockOf(ticket) {
  return ticket.remainingStock ?? 0
}

async function loadData() {
  const data = await getSessionDetail(route.params.id)
  session.value = data
  // ⚠️ 后端 SessionVO 把票种放在 ticketTypes，且余票随票种一起返回（没有独立的 /stock 接口）
  ticketTypes.value = data.ticketTypes || []
  reservationStore.selectSession(data)

  ticketTypes.value.forEach(t => {
    quantityMap.value[t.id] = 0
  })
}

/**
 * ⚠️ 后端提交预约是「单票种」模型（ReservationSubmitDTO 只有一个 ticketTypeId）。
 * 所以这里在 UI 上强制单选：改动某个票种数量时把其它票种清零，
 * 避免用户选了多个票种、提交时被后端静默丢弃或报错。
 */
function onQuantityChange(changed) {
  for (const key of Object.keys(quantityMap.value)) {
    if (String(key) !== String(changed.id)) {
      quantityMap.value[key] = 0
    }
  }
}

async function submitOrder() {
  if (!userStore.isLoggedIn) {
    ElMessage.warning('请先登录')
    router.push('/login?redirect=' + encodeURIComponent(route.fullPath))
    return
  }
  if (totalCount.value === 0) return

  const picked = ticketTypes.value.find(t => (quantityMap.value[t.id] || 0) > 0)
  if (!picked) return

  submitting.value = true
  try {
    // ⚠️ requestId 是后端 @NotBlank 的幂等号；一次点击生成一个
    const orderNo = await submitReservation({
      sessionId: session.value.id,
      ticketTypeId: picked.id,
      quantity: quantityMap.value[picked.id],
      requestId: newRequestId()
    })
    ElMessage.success('预约成功，请在 15 分钟内完成支付')
    router.push({ path: '/reservations', query: { orderNo } })
  } catch (e) {
    ElMessage.error(e.message || '预约失败')
  } finally {
    submitting.value = false
  }
}

function startCountdown() {
  // ⚠️ 优先用后端下发的 countdownToSale（秒），它基于服务端时间，改本机时间无效
  const seconds = session.value?.countdownToSale
  if (!seconds || seconds <= 0) {
    countdownText.value = ''
    return
  }

  let remaining = Number(seconds)
  function tick() {
    if (remaining <= 0) {
      countdownText.value = ''
      clearInterval(countdownTimer)
      return
    }
    const d = Math.floor(remaining / 86400)
    const h = Math.floor((remaining % 86400) / 3600)
    const m = Math.floor((remaining % 3600) / 60)
    const s = Math.floor(remaining % 60)
    const pad = n => String(n).padStart(2, '0')
    countdownText.value = d > 0
      ? `${d}天 ${pad(h)}:${pad(m)}:${pad(s)}`
      : `${pad(h)}:${pad(m)}:${pad(s)}`
    remaining--
  }
  tick()
  countdownTimer = setInterval(tick, 1000)
}

function formatDate(date) {
  return date ? dayjs(date).format('YYYY年MM月DD日 HH:mm') : '-'
}

function statusType(status) {
  const map = { 30: 'success', 40: 'warning', 50: 'info', 60: 'info' }
  return map[status] || 'info'
}

onMounted(() => {
  loadData().then(startCountdown)
})

onUnmounted(() => {
  if (countdownTimer) clearInterval(countdownTimer)
})
</script>

<style scoped lang="scss">
.session-detail {
  .detail-card { margin: 16px 0; }
  .detail-header {
    display: flex; gap: 20px;
    .detail-cover {
      width: 260px; height: 170px; border-radius: 8px; flex-shrink: 0;
      .cover-placeholder {
        width: 100%; height: 170px; display: flex; align-items: center;
        justify-content: center; background: #f5f7fa; color: #c0c4cc; font-size: 13px;
      }
    }
    .detail-info {
      flex: 1;
      h1 { font-size: 22px; margin-bottom: 8px; }
      .detail-desc { color: #606266; margin-bottom: 12px; }
      .detail-meta {
        display: flex; align-items: center; gap: 16px; flex-wrap: wrap;
        color: #909399; font-size: 14px;
        span { display: flex; align-items: center; gap: 4px; }
      }
      .countdown-box {
        margin-top: 16px; display: flex; align-items: center; gap: 8px;
        background: #fdf6ec; border-radius: 6px; padding: 10px 14px; color: #e6a23c;
        .countdown-label { font-size: 14px; }
        .countdown-time { font-size: 18px; font-weight: 700; font-family: monospace; }
      }
      .el-alert { margin-top: 16px; }
    }
  }
  .ticket-card {
    .header-hint { float: right; font-size: 12px; color: #909399; }
    .ticket-item {
      display: flex; justify-content: space-between; align-items: center;
      padding: 12px 0; border-bottom: 1px solid #f0f2f5;
      .ticket-info {
        display: flex; align-items: center; gap: 12px;
        .ticket-name { font-size: 15px; font-weight: 500; }
        .ticket-price { color: #f56c6c; font-weight: 700; }
      }
    }
    .ticket-summary {
      display: flex; justify-content: space-between; align-items: center; margin-top: 20px;
      .summary-info { display: flex; align-items: center; gap: 16px; }
      .total-price { color: #f56c6c; font-size: 20px; font-weight: 700; }
    }
  }
}
</style>