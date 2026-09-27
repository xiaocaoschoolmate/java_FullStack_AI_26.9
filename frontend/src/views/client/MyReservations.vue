<template>
  <div class="my-reservations">
    <h2>我的预约</h2>
    <el-tabs v-model="activeTab">
      <el-tab-pane label="全部" name="all" />
      <el-tab-pane label="待支付" name="unpaid" />
      <el-tab-pane label="已支付" name="paid" />
      <el-tab-pane label="已核销" name="used" />
      <el-tab-pane label="已取消" name="closed" />
    </el-tabs>

    <el-empty v-if="!filteredOrders.length" description="暂无预约记录" />

    <el-card v-for="order in filteredOrders" :key="order.orderNo" class="order-card" shadow="hover">
      <div class="order-header">
        <span class="order-no">订单号：{{ order.orderNo }}</span>
        <el-tag :type="statusType(order.status)">{{ order.statusDesc || statusText(order.status) }}</el-tag>
      </div>
      <div class="order-body">
        <div class="order-session">
          <div class="session-info">
            <h4>{{ order.sessionTitle }}</h4>
            <p>{{ formatDate(order.sessionStartTime) }}</p>
            <p v-if="order.cancelReasonDesc">取消原因：{{ order.cancelReasonDesc }}</p>
          </div>
        </div>
        <div class="order-tickets">
          <div class="ticket-line">
            <span>{{ order.ticketTypeName }} x{{ order.quantity }}</span>
            <span>¥{{ order.amountYuan }}</span>
          </div>
        </div>
      </div>
      <div class="order-footer">
        <span class="order-total">合计：¥{{ order.amountYuan }}</span>
        <div class="order-actions">
          <!-- ⚠️ 按钮显隐与可用性完全以后端下发的 payable / cancellable 为准，
               不再用前端硬编码状态码判断（避免状态码演进后前端失效） -->
          <el-button v-if="order.payable" type="primary" size="small" @click="handlePay(order)">
            去支付
          </el-button>
          <el-button v-if="order.cancellable" size="small" @click="handleCancel(order)">
            取消
          </el-button>
          <span v-if="order.payable && order.countdownSeconds > 0" class="expire-hint">
            剩余支付时间 {{ formatCountdown(order.countdownSeconds) }}
          </span>
        </div>
      </div>
    </el-card>

    <el-pagination
      v-model:current-page="current"
      v-model:page-size="size"
      :total="total"
      layout="prev, pager, next"
      class="pagination"
      @change="loadOrders"
    />
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { getMyOrders, cancelOrder as cancelOrderApi, createPayment, mockPaySuccess } from '@/api/reservation'
import dayjs from 'dayjs'

const activeTab = ref('all')
const orders = ref([])
// ⚠️ 后端分页参数是 current / size
const current = ref(1)
const size = ref(10)
const total = ref(0)

/**
 * ⚠️ 后端 `/reservation/my` 的 status 只接受**单个**状态码，
 * 而「待支付」实际是 10(PENDING_PAY) + 20(PAYING) 两个码，
 * 所以这里在已加载的数据上做本地筛选（翻页数据的完整筛选需后端支持区间查询）。
 * 订单状态码定义见后端 OrderStatus：0/10/20/30/40/50/60/70/80/90
 */
const TAB_STATUS = {
  unpaid: [10, 20],
  paid: [30],
  used: [40],
  closed: [50, 60]
}

const filteredOrders = computed(() => {
  if (activeTab.value === 'all') return orders.value
  const codes = TAB_STATUS[activeTab.value] || []
  return orders.value.filter(o => codes.includes(o.status))
})

async function loadOrders() {
  const res = await getMyOrders({ current: current.value, size: size.value })
  // ⚠️ 分页数据在 records 字段
  orders.value = res?.records || []
  total.value = res?.total || 0
}

/**
 * 支付：后端是两步 —— 先 /pay/{orderNo} 拿 outTradeNo，再 /mock-pay/{outTradeNo} 模拟渠道回调。
 * 真实项目里第二步由支付渠道异步回调，前端不能自己触发。
 */
async function handlePay(order) {
  try {
    const outTradeNo = await createPayment(order.orderNo)
    // ⚠️ 免费订单（金额 0）：后端不发支付流水，直接返回 "FREE_<订单号>" 并把订单置为已支付。
    //    此时不能再调模拟回调接口 —— 没有流水可查，会返回「支付流水不存在」。
    //    判断依据是后端 ReservationOrderServiceImpl.FREE_PAYMENT_PREFIX 常量。
    if (typeof outTradeNo === 'string' && outTradeNo.startsWith('FREE_')) {
      ElMessage.success('预约成功（免费票无需支付）')
      loadOrders()
      return
    }
    await mockPaySuccess(outTradeNo)
    ElMessage.success('支付成功')
    loadOrders()
  } catch (e) {
    ElMessage.error(e.message || '支付失败')
  }
}

async function handleCancel(order) {
  try {
    await ElMessageBox.confirm('确定取消此预约吗？', '提示', { type: 'warning' })
  } catch {
    return // 用户点了取消
  }
  try {
    await cancelOrderApi(order.orderNo)
    ElMessage.success('已取消')
    loadOrders()
  } catch (e) {
    ElMessage.error(e.message || '取消失败')
  }
}

function formatDate(date) {
  return date ? dayjs(date).format('YYYY-MM-DD HH:mm') : '-'
}

function formatCountdown(seconds) {
  const m = Math.floor(seconds / 60)
  const s = seconds % 60
  return `${String(m).padStart(2, '0')}:${String(s).padStart(2, '0')}`
}

function statusType(status) {
  const map = {
    0: 'info', 10: 'warning', 20: 'warning', 30: 'success', 40: 'success',
    50: 'info', 60: 'info', 70: 'warning', 80: 'info', 90: 'danger'
  }
  return map[status] || 'info'
}

function statusText(status) {
  const map = {
    0: '已受理', 10: '待支付', 20: '支付中', 30: '已支付', 40: '已核销',
    50: '已取消', 60: '超时关闭', 70: '退款中', 80: '已退款', 90: '异常'
  }
  return map[status] || '未知'
}

onMounted(loadOrders)
</script>

<style scoped lang="scss">
.my-reservations {
  h2 { margin-bottom: 16px; }
  .order-card {
    margin-bottom: 16px;
    .order-header {
      display: flex; justify-content: space-between; align-items: center;
      margin-bottom: 12px; padding-bottom: 12px; border-bottom: 1px solid #ebeef5;
      .order-no { color: #909399; font-size: 13px; }
    }
    .order-body {
      .order-session {
        margin-bottom: 12px;
        .session-info {
          h4 { margin-bottom: 4px; }
          p { color: #909399; font-size: 13px; margin-bottom: 2px; }
        }
      }
      .order-tickets {
        .ticket-line {
          display: flex; justify-content: space-between;
          color: #606266; font-size: 14px; padding: 4px 0;
        }
      }
    }
    .order-footer {
      display: flex; justify-content: space-between; align-items: center;
      margin-top: 12px; padding-top: 12px; border-top: 1px solid #ebeef5;
      .order-total { color: #f56c6c; font-weight: 700; }
      .order-actions {
        display: flex; align-items: center; gap: 8px;
        .expire-hint { font-size: 12px; color: #e6a23c; }
      }
    }
  }
  .pagination { justify-content: center; margin-top: 24px; }
}
</style>