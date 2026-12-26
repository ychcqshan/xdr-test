<template>
  <div class="page-main">
    <!-- Elite Header -->
    <div class="bento-card page-header-elite mb-10">
      <div class="header-main">
        <div class="title-section">
          <div class="title-with-dot">
            <span class="pulse-dot active"></span>
            <h3>端点远程升级</h3>
          </div>
          <p class="subtitle-elite">集中管理 Agent 升级包仓库，监控全网端点版本平滑演进</p>
        </div>
        <div class="header-actions">
          <el-button type="primary" plain class="elite-button mr-2" :loading="loading" @click="refreshAll">
            <el-icon><Refresh /></el-icon> 刷新
          </el-button>
          <el-button type="primary" class="elite-button shadow-btn" @click="uploadVisible = true">
            <el-icon><Upload /></el-icon> 上传升级包
          </el-button>
        </div>
      </div>
    </div>

    <!-- Main Layout：原先两栏各占 12，表格只有 ~500px 放不下 5 列，
         导致列标题互相重叠、fixed 操作列浮在内容上。改为纵向堆叠，表格吃满宽度。 -->
    <el-row :gutter="24">
      <!-- Upgrade Repository -->
      <el-col :span="24" class="mb-6">
        <div class="bento-card">
          <div class="card-header-elite border-header">
            <h3>升级包中心</h3>
            <span class="count-badge">版本数: {{ packages.length }}</span>
          </div>

          <div class="table-wrapper-elite">
            <el-table :data="packages" v-loading="loading" class="elite-table no-border-table">
              <el-table-column prop="version" label="版本号" width="110">
                <template #default="{ row }">
                  <div class="version-tag-elite">v{{ row.version }}</div>
                </template>
              </el-table-column>
              <el-table-column label="平台 / 架构" width="190">
                <template #default="{ row }">
                  <span class="text-primary-bold">{{ row.platform || '-' }}</span>
                  <span class="text-muted-sm"> / {{ row.arch || '-' }}</span>
                </template>
              </el-table-column>
              <el-table-column label="大小" width="110">
                <template #default="{ row }">
                  <span class="text-muted-sm">{{ formatSize(row.fileSize) }}</span>
                </template>
              </el-table-column>
              <el-table-column label="变更说明" min-width="320">
                <template #default="{ row }">
                  <div class="notes-cell" :title="row.releaseNotes || row.fileName">
                    {{ row.releaseNotes || row.fileName }}
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="180" align="right">
                <template #default="{ row }">
                  <el-button size="small" class="row-btn" @click="handleVerify(row)">校验</el-button>
                  <el-button size="small" type="primary" class="row-btn" @click="handleRollout(row)">灰度下发</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>
      </el-col>

      <!-- Mission Monitoring -->
      <el-col :span="24">
        <div class="bento-card">
          <div class="card-header-elite border-header">
            <div class="header-labels-flex">
              <h3>任务实时流</h3>
              <div class="header-right-actions">
                <el-select v-model="taskStatus" size="small" class="mr-2" style="width: 120px" @change="loadTasks">
                  <el-option label="全部" value="" />
                  <el-option label="待执行" value="PENDING" />
                  <el-option label="下载中" value="DOWNLOADING" />
                  <el-option label="安装中" value="INSTALLING" />
                  <el-option label="成功" value="SUCCESS" />
                  <el-option label="失败" value="FAILED" />
                </el-select>
                <div class="active-tasks-pill">
                  <span class="pulse-dot active small"></span>
                  {{ tasks.length }} 个任务
                </div>
              </div>
            </div>
          </div>

          <div class="table-wrapper-elite">
            <el-table :data="tasks" v-loading="taskLoading" class="elite-table no-border-table" empty-text="暂无升级任务">
              <el-table-column prop="agentId" label="计算终端 ID" width="220">
                <template #default="{ row }">
                  <span class="text-primary-bold mono">{{ row.agentId }}</span>
                </template>
              </el-table-column>

              <el-table-column label="分发进度" min-width="340">
                <template #default="{ row }">
                  <div class="elite-progress-box">
                    <div class="progress-info-elite">
                      <span class="status-label-elite">{{ statusLabel(row.status) }}</span>
                      <span class="version-target">{{ versionOf(row.packageId) }}</span>
                    </div>
                    <el-progress
                      :percentage="row.progress || 0"
                      :status="getProgressStatus(row.status)"
                      :stroke-width="10"
                      :show-text="false"
                      class="elite-progress-bar-thick"
                    />
                    <div v-if="row.errorMessage" class="task-error">{{ row.errorMessage }}</div>
                  </div>
                </template>
              </el-table-column>

              <el-table-column prop="updatedAt" label="最近更新" width="180">
                <template #default="{ row }">
                  <span class="text-muted-sm">{{ formatDateTime(row.updatedAt) }}</span>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>
      </el-col>
    </el-row>

    <!-- 上传对话框 -->
    <el-dialog v-model="uploadVisible" title="上传升级包" width="560px" class="elite-dialog">
      <el-form label-width="88px" class="elite-form">
        <el-form-item label="安装包">
          <el-upload
            :auto-upload="false"
            :limit="1"
            :on-change="onFileChange"
            :on-remove="() => (uploadFile = null)"
          >
            <el-button class="elite-button tertiary">选择文件</el-button>
            <template #tip>
              <div class="upload-tip">支持 exe / zip / tar.gz，单包上限 512MB</div>
            </template>
          </el-upload>
        </el-form-item>
        <el-form-item label="版本号">
          <el-input v-model="uploadForm.version" placeholder="2.1.0" />
        </el-form-item>
        <el-form-item label="目标平台">
          <el-select v-model="uploadForm.platform" style="width: 100%">
            <el-option label="windows" value="windows" />
            <el-option label="win7" value="win7" />
            <el-option label="linux" value="linux" />
            <el-option label="kylin" value="kylin" />
            <el-option label="uos" value="uos" />
            <el-option label="euler" value="euler" />
          </el-select>
        </el-form-item>
        <el-form-item label="架构">
          <el-select v-model="uploadForm.arch" style="width: 100%">
            <el-option label="x86_64" value="x86_64" />
            <el-option label="arm64" value="arm64" />
            <el-option label="loongarch64" value="loongarch64" />
          </el-select>
        </el-form-item>
        <el-form-item label="变更说明">
          <el-input v-model="uploadForm.releaseNotes" type="textarea" :rows="3" placeholder="本次升级的主要内容" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button class="elite-button tertiary" @click="uploadVisible = false">取消</el-button>
        <el-button type="primary" class="elite-button shadow-btn" :loading="uploading" @click="submitUpload">
          上传并计算校验值
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import {
  getUpgradePackages, uploadUpgradePackage, verifyUpgradePackage,
  rolloutUpgrade, getUpgradeTasks
} from '@/api/upgrade'
import { Upload, Refresh } from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { notify } from '@/components/feedback/toastStore'

const packages = ref<any[]>([])
const tasks = ref<any[]>([])
const loading = ref(false)
const taskLoading = ref(false)
const taskStatus = ref('')

const uploadVisible = ref(false)
const uploading = ref(false)
const uploadFile = ref<File | null>(null)
const uploadForm = reactive({
  version: '',
  platform: 'windows',
  arch: 'x86_64',
  releaseNotes: ''
})

onMounted(() => refreshAll())

async function refreshAll() {
  await Promise.all([loadPackages(), loadTasks()])
}

async function loadPackages() {
  loading.value = true
  try {
    const res: any = await getUpgradePackages()
    packages.value = res.data || []
  } finally {
    loading.value = false
  }
}

async function loadTasks() {
  taskLoading.value = true
  try {
    const res: any = await getUpgradeTasks(taskStatus.value || undefined, 50)
    tasks.value = res.data || []
  } finally {
    taskLoading.value = false
  }
}

function onFileChange(file: any) {
  uploadFile.value = file.raw as File
}

function resetUploadForm() {
  uploadFile.value = null
  uploadForm.version = ''
  uploadForm.platform = 'windows'
  uploadForm.arch = 'x86_64'
  uploadForm.releaseNotes = ''
}

async function submitUpload() {
  if (!uploadFile.value) {
    notify.warning('请选择升级包文件')
    return
  }
  if (!uploadForm.version.trim()) {
    notify.warning('请填写版本号')
    return
  }

  const form = new FormData()
  form.append('file', uploadFile.value)
  form.append('version', uploadForm.version.trim())
  form.append('platform', uploadForm.platform)
  form.append('arch', uploadForm.arch)
  if (uploadForm.releaseNotes) form.append('releaseNotes', uploadForm.releaseNotes)

  uploading.value = true
  try {
    await uploadUpgradePackage(form)
    notify.success('上传成功，已计算 SHA-256')
    uploadVisible.value = false
    resetUploadForm()
    await loadPackages()
  } finally {
    uploading.value = false
  }
}

async function handleVerify(row: any) {
  try {
    const res: any = await verifyUpgradePackage(row.id)
    const data = res.data || {}
    if (!data.exists) {
      notify.error('磁盘上找不到该升级包', '请重新上传')
    } else if (data.match) {
      notify.success(`校验通过：${String(data.actual).slice(0, 16)}…`)
    } else {
      notify.error('校验不通过', `期望 ${String(data.expected).slice(0, 12)}… 实际 ${String(data.actual).slice(0, 12)}…`)
    }
    await loadPackages()
  } catch { /* 拦截器已提示 */ }
}

async function handleRollout(row: any) {
  try {
    const result: any = await ElMessageBox.prompt(
      '输入目标 Agent ID，多个用英文逗号分隔。任务创建后由 Agent 拉取执行。',
      `灰度下发 v${row.version}`,
      { confirmButtonText: '下发', cancelButtonText: '取消', inputPlaceholder: 'AGENT-XXXX, AGENT-YYYY' }
    )
    const agentIds = String(result?.value || '').split(/[,，\s]+/).map((s: string) => s.trim()).filter(Boolean)
    if (!agentIds.length) {
      notify.warning('至少填写一个 Agent ID')
      return
    }
    const res: any = await rolloutUpgrade(row.id, agentIds, 100)
    const data = res.data || {}
    notify.success(`已创建 ${data.created ?? 0} 个下发任务`, `跳过 ${data.skipped ?? 0} 个重复任务`)
    await loadTasks()
  } catch (e: any) {
    if (e !== 'cancel' && e !== 'close') { /* 拦截器已提示 */ }
  }
}

function versionOf(packageId: string) {
  const pkg = packages.value.find(p => p.id === packageId)
  return pkg ? `目标版本: v${pkg.version}` : ''
}

function formatSize(size?: number) {
  if (!size) return '-'
  if (size < 1024) return `${size} B`
  if (size < 1024 * 1024) return `${(size / 1024).toFixed(1)} KB`
  return `${(size / 1024 / 1024).toFixed(1)} MB`
}

/** 后端返回 ISO 串（T 分隔），直接展示会挤成一行，统一成 YYYY-MM-DD HH:mm */
function formatDateTime(val?: string) {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 16)
}

function getProgressStatus(status: string) {
  if (status === 'SUCCESS') return 'success'
  if (status === 'FAILED') return 'exception'
  return ''
}

function statusLabel(status: string) {
  const map: Record<string, string> = {
    PENDING: '待执行',
    DOWNLOADING: '升级包下载中',
    INSTALLING: '解压与安装中',
    SUCCESS: '升级已完成',
    FAILED: '升级失败'
  }
  return map[status] || status
}
</script>

<style scoped>
.page-header-elite { padding: 32px; }
.header-main { display: flex; justify-content: space-between; align-items: flex-start; }
.subtitle-elite { margin: 8px 0 0 0; color: var(--text-muted); font-size: 14px; }
.header-actions { display: flex; align-items: center; }
.mr-2 { margin-right: 8px; }

.border-header { padding: 20px 32px; border-bottom: 1px solid var(--card-border); }
.header-labels-flex { display: flex; justify-content: space-between; align-items: center; gap: 24px; flex-wrap: wrap; width: 100%; }
.header-right-actions { display: flex; align-items: center; gap: 10px; }

.count-badge { font-size: 12px; color: var(--text-muted); font-weight: 700; background: var(--bg-pale); padding: 4px 12px; border-radius: 20px; }

.active-tasks-pill { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--primary-color); font-weight: 800; background: var(--bg-pale); padding: 4px 12px; border-radius: 20px; }

.table-wrapper-elite { padding: 8px 16px 16px; }
.version-tag-elite { display: inline-block; padding: 3px 9px; background: #EEF2FF; border-radius: 6px; font-size: 11px; font-weight: 800; color: #4F46E5; }

.text-primary-bold { font-weight: 700; color: var(--text-primary); }
.text-muted-sm { font-size: 12px; color: var(--text-muted); }
.mono { font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace; font-size: 12px; }

/* 变更说明：最多两行，超出省略，完整内容走 title 悬浮 */
.notes-cell {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.55;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  word-break: break-word;
}

.row-btn { font-weight: 700 !important; border-radius: 9px !important; }
.row-btn + .row-btn { margin-left: 8px !important; }

.elite-progress-box { padding: 6px 0; }
.progress-info-elite { display: flex; justify-content: space-between; align-items: center; gap: 16px; margin-bottom: 8px; }
.status-label-elite { font-size: 12px; font-weight: 700; color: var(--text-primary); }
.version-target { font-size: 11px; font-weight: 600; color: var(--text-muted); white-space: nowrap; }
.task-error { margin-top: 6px; font-size: 11px; color: #DC2626; }

.elite-progress-bar-thick :deep(.el-progress-bar__outer) { background: #F1F5F9 !important; border-radius: 6px; overflow: hidden; height: 10px !important; }

.upload-tip { font-size: 12px; color: var(--text-muted); margin-top: 4px; }
</style>
