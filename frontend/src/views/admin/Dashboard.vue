<template>
  <div class="dashboard-page">
    <!-- 数据口径说明：看板读的是预聚合表，由定时任务刷新，因此有延迟 -->
    <el-alert
      type="info"
      show-icon
      :closable="false"
      title="数据说明"
      style="margin-bottom:16px"
    >
      <template #default>
        看板数据来自预聚合表 <code>t_daily_stat</code>，由 <code>DailyStatRollupTask</code>
        每 5 分钟汇总一次（应用启动后约 1 分钟首次汇总），因此数据最长滞后 5 分钟。
        这样设计是为了让看板查询不扫订单明细表，避免运营看板拖慢抢票链路。
      </template>
    </el-alert>

    <!-- 统计卡片 -->
    <el-row :gutter="16">
      <el-col :xs="24" :sm="12" :md="6">
        <el-card class="stat-card">
          <div class="stat-icon" style="background:#409EFF20;color:#409EFF"><el-icon size="32"><User /></el-icon></div>
          <div class="stat-info">
            <div class="stat-value">{{ stats.totalUsers || 0 }}</div>
            <div class="stat-label">总用户数</div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="12" :md="6">
        <el-card class="stat-card">
          <div class="stat-icon" style="background:#67C23A20;color:#67C23A"><el-icon size="32"><Tickets /></el-icon></div>
          <div class="stat-info">
            <div class="stat-value">{{ stats.totalOrders || 0 }}</div>
            <div class="stat-label">总订单数</div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="12" :md="6">
        <el-card class="stat-card">
          <div class="stat-icon" style="background:#E6A23C20;color:#E6A23C"><el-icon size="32"><Money /></el-icon></div>
          <div class="stat-info">
            <div class="stat-value">¥{{ (stats.totalRevenue || 0).toLocaleString() }}</div>
            <div class="stat-label">总营收</div>
          </div>
        </el-card>
      </el-col>
      <el-col :xs="24" :sm="12" :md="6">
        <el-card class="stat-card">
          <div class="stat-icon" style="background:#F56C6C20;color:#F56C6C"><el-icon size="32"><ChatDotRound /></el-icon></div>
          <div class="stat-info">
            <div class="stat-value">{{ stats.aiChats || 0 }}</div>
            <div class="stat-label">AI 对话数</div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <!-- 图表 -->
    <el-row :gutter="16" class="chart-row">
      <el-col :xs="24" :md="16">
        <el-card>
          <template #header><span>近 7 日订单趋势</span></template>
          <v-chart :option="orderChartOption" autoresize style="height:320px" />
        </el-card>
      </el-col>
      <el-col :xs="24" :md="8">
        <el-card>
          <template #header><span>热门场次 TOP5</span></template>
          <div v-for="(item, i) in topSessions" :key="i" class="top-session-item">
            <span class="top-rank" :class="{ top3: i < 3 }">{{ i + 1 }}</span>
            <span class="top-name">{{ item.title }}</span>
            <span class="top-count">{{ item.orderCount }} 单</span>
          </div>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script setup>
import { ref, onMounted, computed } from 'vue'
import { use } from 'echarts/core'
import { CanvasRenderer } from 'echarts/renderers'
import { LineChart, BarChart } from 'echarts/charts'
import { GridComponent, TooltipComponent, LegendComponent } from 'echarts/components'
import VChart from 'vue-echarts'
import { getDashboardStats, getDailyOrders, getTopSessions } from '@/api/admin'
import dayjs from 'dayjs'

use([CanvasRenderer, LineChart, BarChart, GridComponent, TooltipComponent, LegendComponent])

const stats = ref({})
const dailyOrders = ref([])
const topSessions = ref([])

const orderChartOption = computed(() => ({
  tooltip: { trigger: 'axis' },
  xAxis: {
    type: 'category',
    data: dailyOrders.value.map(d => dayjs(d.date).format('MM-DD'))
  },
  yAxis: { type: 'value' },
  series: [
    {
      name: '订单数',
      type: 'line',
      smooth: true,
      data: dailyOrders.value.map(d => d.count),
      areaStyle: {
        color: {
          type: 'linear', x: 0, y: 0, x2: 0, y2: 1,
          colorStops: [
            { offset: 0, color: 'rgba(64,158,255,0.3)' },
            { offset: 1, color: 'rgba(64,158,255,0.05)' }
          ]
        }
      },
      itemStyle: { color: '#409EFF' }
    },
    {
      name: '营收',
      type: 'bar',
      data: dailyOrders.value.map(d => d.revenue),
      itemStyle: { color: '#67C23A', borderRadius: [4, 4, 0, 0] }
    }
  ],
  legend: { data: ['订单数', '营收'], bottom: 0 }
}))

const loadFailed = ref(false)

async function loadDashboard() {
  // ⚠️ 后端接口未实现时会 404，这里必须兜住异常，
  //    否则 Promise.all 的 rejection 会变成未捕获错误刷满控制台。
  try {
    const [s, d, t] = await Promise.all([
      getDashboardStats(),
      getDailyOrders(7),
      getTopSessions()
    ])
    stats.value = s || {}
    dailyOrders.value = d || []
    topSessions.value = t || []
    loadFailed.value = false
  } catch {
    loadFailed.value = true
    stats.value = {}
    dailyOrders.value = []
    topSessions.value = []
  }
}

onMounted(loadDashboard)
</script>

<style scoped lang="scss">
.dashboard-page {
  .stat-card {
    display: flex; align-items: center; gap: 16px; padding: 8px;
    .stat-icon {
      width: 64px; height: 64px; border-radius: 12px;
      display: flex; align-items: center; justify-content: center;
    }
    .stat-info {
      .stat-value { font-size: 24px; font-weight: 700; color: #303133; }
      .stat-label { font-size: 14px; color: #909399; margin-top: 4px; }
    }
  }
  .chart-row { margin-top: 16px; }
  .top-session-item {
    display: flex; align-items: center; gap: 12px;
    padding: 10px 0; border-bottom: 1px solid #f0f0f0;
    .top-rank {
      width: 24px; height: 24px; border-radius: 50%;
      background: #f0f0f0; color: #909399;
      display: flex; align-items: center; justify-content: center;
      font-size: 12px; font-weight: 700;
      &.top3 { background: #409EFF; color: #fff; }
    }
    .top-name { flex: 1; font-size: 14px; }
    .top-count { color: #909399; font-size: 13px; }
  }
}
</style>
