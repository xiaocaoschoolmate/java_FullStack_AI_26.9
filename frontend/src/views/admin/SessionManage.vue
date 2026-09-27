<template>
  <div class="session-manage">
    <div class="toolbar">
      <el-button type="primary" :icon="Plus" @click="openDialog()">新增场次</el-button>
      <el-select v-model="statusFilter" placeholder="全部状态" clearable style="width:140px;margin-left:12px" @change="handleSearch">
        <el-option v-for="(label, code) in STATUS_TEXT" :key="code" :label="label" :value="Number(code)" />
      </el-select>
      <el-input v-model="searchKeyword" placeholder="搜索场次名称（当前页过滤）" clearable style="width:260px;margin-left:12px">
        <template #prefix><el-icon><Search /></el-icon></template>
      </el-input>
    </div>

    <el-table :data="displaySessions" v-loading="loading" stripe>
      <el-table-column prop="id" label="ID" width="90" />
      <el-table-column label="封面" width="100">
        <template #default="{ row }">
          <el-image :src="row.coverUrl" fit="cover" style="width:60px;height:40px;border-radius:4px" />
        </template>
      </el-table-column>
      <el-table-column prop="title" label="场次名称" min-width="180" />
      <el-table-column prop="venueName" label="场馆" width="140" />
      <el-table-column label="开始时间" width="160">
        <template #default="{ row }">{{ formatDate(row.startTime) }}</template>
      </el-table-column>
      <el-table-column label="库存" width="120">
        <template #default="{ row }">
          {{ row.remainingStock ?? 0 }} / {{ row.totalStock ?? 0 }}
        </template>
      </el-table-column>
      <el-table-column label="状态" width="100">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)">{{ row.statusDesc || statusText(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column label="操作" width="220" fixed="right">
        <template #default="{ row }">
          <el-button link type="primary" @click="openDialog(row)">编辑</el-button>
          <el-button link type="success" @click="handlePublish(row.id)">发布</el-button>
          <el-button link type="warning" @click="handleOffline(row.id)">下架</el-button>
          <el-popconfirm title="确定删除吗？" @confirm="handleDelete(row.id)">
            <template #reference><el-button link type="danger">删除</el-button></template>
          </el-popconfirm>
        </template>
      </el-table-column>
    </el-table>

    <el-pagination
      v-model:current-page="current"
      v-model:page-size="size"
      :total="total"
      layout="total, prev, pager, next"
      class="pagination"
      @change="loadSessions"
    />

    <!-- 新增/编辑弹窗 -->
    <el-dialog v-model="dialogVisible" :title="isEdit ? '编辑场次' : '新增场次'" width="720px">
      <el-alert
        v-if="isEdit"
        type="info"
        :closable="false"
        show-icon
        title="编辑仅支持修改基本信息与时间；票种不支持改动（后端 SessionUpdateDTO 未开放票种字段）"
        style="margin-bottom:12px"
      />
      <el-form :model="form" :rules="formRules" ref="formRef" label-width="110px">
        <el-form-item label="场次名称" prop="title">
          <el-input v-model="form.title" placeholder="请输入场次名称" />
        </el-form-item>
        <el-form-item label="分类" prop="category">
          <el-select v-model="form.category" placeholder="选择分类" :disabled="isEdit">
            <el-option label="体检" :value="1" />
            <el-option label="疫苗" :value="2" />
            <el-option label="景区" :value="3" />
            <el-option label="考场" :value="4" />
            <el-option label="政务" :value="5" />
            <el-option label="餐饮" :value="6" />
          </el-select>
        </el-form-item>
        <el-form-item label="场馆名称" prop="venueName">
          <el-input v-model="form.venueName" placeholder="请输入场馆名称" />
        </el-form-item>
        <el-form-item label="详细地址" prop="address">
          <el-input v-model="form.address" placeholder="请输入详细地址" />
        </el-form-item>
        <el-form-item label="封面图 URL" prop="coverUrl">
          <el-input v-model="form.coverUrl" placeholder="https://..." />
        </el-form-item>

        <el-form-item label="场次开始" prop="startTime">
          <el-date-picker v-model="form.startTime" type="datetime" value-format="YYYY-MM-DD HH:mm:ss" placeholder="选择场次开始时间" style="width:100%" />
        </el-form-item>
        <el-form-item label="场次结束" prop="endTime">
          <el-date-picker v-model="form.endTime" type="datetime" value-format="YYYY-MM-DD HH:mm:ss" placeholder="选择场次结束时间" style="width:100%" />
        </el-form-item>
        <el-form-item label="开售时间" prop="saleStartTime">
          <el-date-picker v-model="form.saleStartTime" type="datetime" value-format="YYYY-MM-DD HH:mm:ss" placeholder="选择开售时间" style="width:100%" />
        </el-form-item>
        <el-form-item label="停售时间" prop="saleEndTime">
          <el-date-picker v-model="form.saleEndTime" type="datetime" value-format="YYYY-MM-DD HH:mm:ss" placeholder="选择停售时间" style="width:100%" />
        </el-form-item>
        <el-form-item label="每人限购" prop="perUserLimit">
          <el-input-number v-model="form.perUserLimit" :min="1" :max="10" />
        </el-form-item>

        <!-- 票种：仅新增时必填（后端要求至少 1 个） -->
        <template v-if="!isEdit">
          <el-divider content-position="left">票种（至少 1 个）</el-divider>
          <div v-for="(t, idx) in form.ticketTypes" :key="idx" class="ticket-row">
            <el-input v-model="t.name" placeholder="票种名称" style="width:150px" />
            <el-select v-model="t.ticketKind" placeholder="类型" style="width:140px">
              <el-option v-for="k in TICKET_KINDS" :key="k.value" :label="k.label" :value="k.value" />
            </el-select>
            <el-input-number v-model="t.priceCent" :min="0" placeholder="单价(分)" />
            <el-input-number v-model="t.totalStock" :min="1" placeholder="库存" />
            <el-button link type="danger" :disabled="form.ticketTypes.length <= 1" @click="removeTicket(idx)">删除</el-button>
          </div>
          <el-button link type="primary" :icon="Plus" @click="addTicket">添加票种</el-button>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="submitting" @click="handleSubmit">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, computed, reactive, onMounted } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Search } from '@element-plus/icons-vue'
import {
  getAdminSessions,
  createSession,
  updateSession,
  deleteSession,
  publishSession,
  offlineSession
} from '@/api/admin'
import dayjs from 'dayjs'

/** 会话状态码（后端 SessionStatus）：0草稿 10待发布 20已发布 30放票中 40已售罄 50已结束 60已下架 */
const STATUS_TEXT = {
  0: '草稿', 10: '待发布', 20: '已发布', 30: '放票中', 40: '已售罄', 50: '已结束', 60: '已下架'
}

/** 票种类型（后端 TicketKind）：1免费 2普通付费 3可退 4会员专享 5凭证兑换 */
const TICKET_KINDS = [
  { label: '免费票', value: 1 },
  { label: '普通付费票', value: 2 },
  { label: '可退票', value: 3 },
  { label: '会员专享票', value: 4 },
  { label: '凭证兑换票', value: 5 }
]

const loading = ref(false)
const sessions = ref([])
const searchKeyword = ref('')
const statusFilter = ref(null)
// ⚠️ 后端分页参数为 current / size
const current = ref(1)
const size = ref(10)
const total = ref(0)
const dialogVisible = ref(false)
const isEdit = ref(false)
const submitting = ref(false)
const formRef = ref(null)

function emptyTicket() {
  return { name: '', ticketKind: 2, priceCent: 0, totalStock: 100 }
}

function emptyForm() {
  return {
    id: null,
    title: '',
    category: 1,
    venueName: '',
    address: '',
    coverUrl: '',
    startTime: '',
    endTime: '',
    saleStartTime: '',
    saleEndTime: '',
    perUserLimit: 2,
    ticketTypes: [emptyTicket()]
  }
}

const form = reactive(emptyForm())

const formRules = {
  title: [{ required: true, message: '请输入场次名称', trigger: 'blur' }],
  category: [{ required: true, message: '请选择分类', trigger: 'change' }],
  venueName: [{ required: true, message: '请输入场馆名称', trigger: 'blur' }],
  startTime: [{ required: true, message: '请选择场次开始时间', trigger: 'change' }],
  endTime: [{ required: true, message: '请选择场次结束时间', trigger: 'change' }],
  saleStartTime: [{ required: true, message: '请选择开售时间', trigger: 'change' }],
  saleEndTime: [{ required: true, message: '请选择停售时间', trigger: 'change' }],
  perUserLimit: [{ required: true, message: '请输入每人限购数', trigger: 'blur' }]
}

/** 后端无 keyword 参数，关键词只能对当前页做本地过滤 */
const displaySessions = computed(() => {
  if (!searchKeyword.value) return sessions.value
  const kw = searchKeyword.value.toLowerCase()
  return sessions.value.filter(s => s.title?.toLowerCase().includes(kw))
})

async function loadSessions() {
  loading.value = true
  try {
    const res = await getAdminSessions({
      current: current.value,
      size: size.value,
      status: statusFilter.value ?? undefined
    })
    // ⚠️ 分页数据在 records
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

function addTicket() {
  form.ticketTypes.push(emptyTicket())
}

function removeTicket(idx) {
  form.ticketTypes.splice(idx, 1)
}

function openDialog(row = null) {
  isEdit.value = !!row
  Object.assign(form, emptyForm())
  if (row) {
    // 编辑：只回填后端 SessionUpdateDTO 支持修改的字段
    Object.assign(form, {
      id: row.id,
      title: row.title,
      category: row.category,
      venueName: row.venueName,
      address: row.address,
      coverUrl: row.coverUrl,
      startTime: row.startTime,
      endTime: row.endTime,
      saleStartTime: row.saleStartTime,
      saleEndTime: row.saleEndTime,
      perUserLimit: row.perUserLimit
    })
  }
  dialogVisible.value = true
}

async function handleSubmit() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  submitting.value = true
  try {
    if (isEdit.value) {
      // ⚠️ 更新走 POST /admin/session/update，请求体必须带 id
      await updateSession({
        id: form.id,
        title: form.title,
        venueName: form.venueName,
        address: form.address,
        coverUrl: form.coverUrl,
        startTime: form.startTime,
        endTime: form.endTime,
        saleStartTime: form.saleStartTime,
        saleEndTime: form.saleEndTime,
        perUserLimit: form.perUserLimit
      })
      ElMessage.success('更新成功')
    } else {
      // ⚠️ 创建走 POST /admin/session/create，必须带 ticketTypes
      await createSession({
        title: form.title,
        category: form.category,
        venueName: form.venueName,
        address: form.address,
        coverUrl: form.coverUrl,
        startTime: form.startTime,
        endTime: form.endTime,
        saleStartTime: form.saleStartTime,
        saleEndTime: form.saleEndTime,
        perUserLimit: form.perUserLimit,
        ticketTypes: form.ticketTypes.map(t => ({
          name: t.name,
          priceCent: t.priceCent,
          totalStock: t.totalStock,
          ticketKind: t.ticketKind
        }))
      })
      ElMessage.success('创建成功')
    }
    dialogVisible.value = false
    loadSessions()
  } catch (e) {
    ElMessage.error(e.message || '操作失败')
  } finally {
    submitting.value = false
  }
}

async function handleDelete(id) {
  try {
    await deleteSession(id)
    ElMessage.success('删除成功')
    loadSessions()
  } catch (e) {
    ElMessage.error(e.message || '删除失败')
  }
}

async function handlePublish(id) {
  try {
    await publishSession(id)
    ElMessage.success('发布成功')
    loadSessions()
  } catch (e) {
    ElMessage.error(e.message || '发布失败')
  }
}

async function handleOffline(id) {
  try {
    const { value } = await ElMessageBox.prompt('请输入下架原因', '下架场次', {
      inputValue: '运营手动下架',
      type: 'warning'
    })
    await offlineSession(id, value || '运营手动下架')
    ElMessage.success('已下架')
    loadSessions()
  } catch {
    // 用户取消
  }
}

function formatDate(date) {
  return date ? dayjs(date).format('YYYY-MM-DD HH:mm') : '-'
}

function statusType(status) {
  const map = { 30: 'success', 40: 'warning', 50: 'info', 60: 'info' }
  return map[status] || 'info'
}

function statusText(status) {
  return STATUS_TEXT[status] || '未知'
}

onMounted(loadSessions)
</script>

<style scoped lang="scss">
.session-manage {
  .toolbar { margin-bottom: 16px; display: flex; align-items: center; }
  .ticket-row {
    display: flex; align-items: center; gap: 8px; margin-bottom: 8px;
  }
  .pagination { justify-content: flex-end; margin-top: 16px; }
}
</style>