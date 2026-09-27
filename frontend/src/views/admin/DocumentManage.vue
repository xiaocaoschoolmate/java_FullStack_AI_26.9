<template>
  <div class="document-manage">

    <div class="toolbar">
      <el-button type="primary" :icon="Upload" @click="showUpload = true">上传文档</el-button>
    </div>

    <el-table :data="documents" v-loading="loading" stripe>
      <el-table-column prop="id" label="ID" width="180" />
      <el-table-column prop="title" label="文档标题" min-width="200" />
      <el-table-column prop="fileName" label="文件名" width="180" />
      <el-table-column label="状态" width="120">
        <template #default="{ row }">
          <el-tag :type="statusType(row.status)">{{ statusText(row.status) }}</el-tag>
        </template>
      </el-table-column>
      <el-table-column prop="chunkCount" label="分块数" width="100" />
      <el-table-column prop="createTime" label="上传时间" width="160">
        <template #default="{ row }">{{ formatDate(row.createTime) }}</template>
      </el-table-column>
      <el-table-column label="操作" width="120">
        <template #default="{ row }">
          <el-popconfirm title="确定删除吗？" @confirm="handleDelete(row.id)">
            <template #reference><el-button link type="danger">删除</el-button></template>
          </el-popconfirm>
        </template>
      </el-table-column>
    </el-table>

    <!-- 上传弹窗 -->
    <el-dialog v-model="showUpload" title="上传知识文档" width="500px">
      <el-form :model="uploadForm" label-width="80px">
        <el-form-item label="标题">
          <el-input v-model="uploadForm.title" placeholder="文档标题（用于 AI 检索）" />
        </el-form-item>
        <el-form-item label="文件">
          <el-upload
            ref="uploadRef"
            action="/api/ai/chat/document/upload"
            :headers="uploadHeaders"
            :data="{ title: uploadForm.title }"
            :limit="1"
            :auto-upload="false"
            :on-success="onUploadSuccess"
            :on-error="onUploadError"
            accept=".md,.pdf,.doc,.docx,.txt"
          >
            <el-button type="primary">选择文件</el-button>
            <template #tip>
              <div class="el-upload__tip">支持 .md .pdf .doc .docx .txt，不超过 50MB</div>
            </template>
          </el-upload>
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="showUpload = false">取消</el-button>
        <el-button type="primary" @click="submitUpload">上传</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup>
import { ref, onMounted, computed, reactive } from 'vue'
import { ElMessage } from 'element-plus'
import { Upload } from '@element-plus/icons-vue'
import { useUserStore } from '@/stores/user'
import { getAdminDocuments, deleteDocument } from '@/api/admin'
import dayjs from 'dayjs'

const userStore = useUserStore()
const loading = ref(false)
const documents = ref([])
const showUpload = ref(false)
const uploadRef = ref(null)
const uploadForm = reactive({ title: '' })

const uploadHeaders = computed(() => ({
  Authorization: userStore.token ? `Bearer ${userStore.token}` : ''
}))

async function loadDocuments() {
  loading.value = true
  try {
    const res = await getAdminDocuments()
    // ⚠️ 后端接口未实现（404）时兜住异常，避免未捕获 Promise 错误
    documents.value = res || []
  } catch {
    documents.value = []
  } finally {
    loading.value = false
  }
}

function submitUpload() {
  uploadRef.value?.submit()
}

/** el-upload 的 on-success 拿的是原始 Result 响应，不走 axios 拦截器，需自行判断 code */
function onUploadSuccess(res) {
  if (res?.code !== 0) {
    ElMessage.error('上传失败：' + (res?.message || '未知错误'))
    return
  }
  ElMessage.success('文档上传成功，正在后台解析与向量化...')
  showUpload.value = false
  uploadForm.title = ''
  uploadRef.value?.clearFiles()
  loadDocuments()
}

function onUploadError(err) {
  ElMessage.error('上传失败：' + (err?.message || '未知错误'))
}

async function handleDelete(id) {
  try {
    await deleteDocument(id)
    ElMessage.success('删除成功')
    loadDocuments()
  } catch (e) {
    ElMessage.error(e.message || '删除失败')
  }
}

function formatDate(date) {
  return date ? dayjs(date).format('YYYY-MM-DD HH:mm') : '-'
}

/**
 * 文档状态码（后端 t_ai_document.status）：
 * 0待处理 10解析中 20向量化中 30已生效 40失败 50已下线
 * ⚠️ 旧版代码按 0~3 映射，与后端真实的「十位段」码值完全不匹配。
 */
function statusType(status) {
  const map = { 0: 'info', 10: 'warning', 20: 'warning', 30: 'success', 40: 'danger', 50: 'info' }
  return map[status] || 'info'
}

function statusText(status) {
  const map = { 0: '待处理', 10: '解析中', 20: '向量化中', 30: '已生效', 40: '失败', 50: '已下线' }
  return map[status] || '未知'
}

onMounted(loadDocuments)
</script>

<style scoped lang="scss">
.document-manage {
  .toolbar { margin-bottom: 16px; }
}
</style>
