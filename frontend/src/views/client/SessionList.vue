<template>
  <div class="session-list-page">
    <div class="search-bar">
      <el-input v-model="searchKeyword" placeholder="搜索场次名称" clearable style="width: 300px" @keyup.enter="handleSearch">
        <template #prefix><el-icon><Search /></el-icon></template>
      </el-input>
      <el-select v-model="categoryFilter" placeholder="全部分类" clearable style="width: 140px">
        <el-option label="体检" :value="1" />
        <el-option label="疫苗" :value="2" />
        <el-option label="景区" :value="3" />
        <el-option label="考场" :value="4" />
        <el-option label="政务" :value="5" />
        <el-option label="餐饮" :value="6" />
      </el-select>
      <el-button type="primary" @click="handleSearch">查询</el-button>
    </div>

    <el-row :gutter="16" v-loading="loading">
      <el-col v-for="session in displaySessions" :key="session.id" :xs="24" :sm="12" :md="8" :lg="6">
        <el-card class="session-card" shadow="hover" @click="goDetail(session.id)">
          <div class="session-image">
            <el-image :src="session.coverUrl" fit="cover">
              <template #error><div class="image-placeholder">暂无图片</div></template>
            </el-image>
            <el-tag :type="statusType(session.status)" class="session-status">
              {{ session.statusDesc || statusText(session.status) }}
            </el-tag>
          </div>
          <div class="session-info">
            <h3 class="session-title">{{ session.title }}</h3>
            <p class="session-time">
              <el-icon><Clock /></el-icon>
              {{ formatDate(session.startTime) }}
            </p>
            <p class="session-location">
              <el-icon><Location /></el-icon>
              {{ session.venueName || '待定' }}
            </p>
            <p class="session-stock">
              余票 {{ session.remainingStock ?? 0 }} / {{ session.totalStock ?? 0 }}
            </p>
            <div class="session-footer">
              <span class="session-price">¥{{ minPrice(session) }} 起</span>
              <el-button
                type="primary"
                size="small"
                :disabled="session.canReserve === false"
                @click.stop="goDetail(session.id)"
              >
                {{ session.canReserve === false ? '暂不可约' : '立即预约' }}
              </el-button>
            </div>
          </div>
        </el-card>
      </el-col>
    </el-row>

    <el-empty v-if="!loading && !displaySessions.length" description="暂无场次" />

    <el-pagination
      v-model:current-page="current"
      v-model:page-size="size"
      :total="total"
      layout="prev, pager, next"
      class="pagination"
      @change="loadSessions"
    />
  </div>
</template>

<script setup>
import { ref, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import { getSessionList } from '@/api/session'
import dayjs from 'dayjs'

const router = useRouter()

const loading = ref(false)
const searchKeyword = ref('')
const categoryFilter = ref('')
// ⚠️ 后端 PageQuery 用的字段是 current / size（不是 page）
const current = ref(1)
const size = ref(12)
const total = ref(0)
const sessions = ref([])

/**
 * ⚠️ 后端 `/session/list` **没有 keyword 参数**，所以关键词只能在「当前页结果」上做本地过滤。
 * 这是已知功能缺口（后端加 title 模糊查询即可完善），已记录在 README。
 */
const displaySessions = computed(() => {
  if (!searchKeyword.value) return sessions.value
  const kw = searchKeyword.value.toLowerCase()
  return sessions.value.filter(s => s.title?.toLowerCase().includes(kw))
})

async function loadSessions() {
  loading.value = true
  try {
    const res = await getSessionList({
      current: current.value,
      size: size.value,
      category: categoryFilter.value || undefined
    })
    // ⚠️ 分页数据在 records 字段（PageResult），不是 list
    sessions.value = res?.records || []
    total.value = res?.total || 0
  } finally {
    loading.value = false
  }
}

function handleSearch() {
  current.value = 1
  loadSessions()
}

function goDetail(id) {
  router.push(`/sessions/${id}`)
}

function formatDate(date) {
  return date ? dayjs(date).format('MM月DD日 HH:mm') : '-'
}

/** 取票种最低价展示（后端 SessionVO 没有 minPrice 字段） */
function minPrice(session) {
  const prices = (session.ticketTypes || [])
    .map(t => Number(t.priceYuan))
    .filter(p => !Number.isNaN(p))
  return prices.length ? Math.min(...prices) : '0.00'
}

/** 会话状态码：0草稿 10待发布 20已发布 30放票中 40已售罄 50已结束 60已下架 */
function statusType(status) {
  const map = { 30: 'success', 40: 'warning', 50: 'info', 60: 'info' }
  return map[status] || 'info'
}

function statusText(status) {
  const map = { 0: '草稿', 10: '待发布', 20: '已发布', 30: '放票中', 40: '已售罄', 50: '已结束', 60: '已下架' }
  return map[status] || '未知'
}

onMounted(loadSessions)
</script>

<style scoped lang="scss">
.session-list-page {
  .search-bar { display: flex; gap: 12px; margin-bottom: 20px; }
  .session-card {
    margin-bottom: 16px; cursor: pointer; transition: transform 0.2s;
    &:hover { transform: translateY(-4px); }
    .session-image {
      position: relative; height: 160px; overflow: hidden; border-radius: 4px;
      .el-image { width: 100%; height: 100%; }
      .image-placeholder {
        width: 100%; height: 160px; display: flex; align-items: center;
        justify-content: center; background: #f5f7fa; color: #c0c4cc; font-size: 13px;
      }
      .session-status { position: absolute; top: 8px; right: 8px; }
    }
    .session-info {
      padding: 12px 0 0;
      .session-title { font-size: 16px; font-weight: 600; margin-bottom: 8px; color: #303133; }
      .session-time, .session-location {
        font-size: 13px; color: #909399; display: flex; align-items: center; gap: 4px; margin-bottom: 4px;
      }
      .session-stock { font-size: 12px; color: #67c23a; margin-bottom: 4px; }
      .session-footer {
        display: flex; justify-content: space-between; align-items: center; margin-top: 12px;
        .session-price { color: #f56c6c; font-size: 18px; font-weight: 700; }
      }
    }
  }
  .pagination { justify-content: center; margin-top: 24px; }
}
</style>