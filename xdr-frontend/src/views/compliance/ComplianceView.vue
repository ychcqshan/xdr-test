<template>
  <div class="page-main">
    <!-- Elite Header -->
    <div class="bento-card page-header-elite mb-10">
      <div class="header-main">
        <div class="title-section">
          <div class="title-with-dot">
            <span class="pulse-dot active"></span>
            <h3>合规治理中心</h3>
          </div>
          <p class="subtitle-elite">追踪端点合规水位线，基于等保 2.0 及 ISO 27001 标准自动化评估 Agent 原子项</p>
        </div>
        <div class="header-actions">
          <el-button class="elite-button secondary" @click="exportReport">
            <el-icon><Download /></el-icon> 导出合规报告
          </el-button>
          <el-button type="primary" class="elite-button shadow-btn" @click="startFullAssessment">
            <el-icon><Refresh /></el-icon> 启动全量扫描
          </el-button>
        </div>
      </div>
    </div>

    <!-- Compliance Stats Bento -->
    <el-row :gutter="24" class="mb-10">
      <el-col :span="8">
        <div class="bento-card stats-card-elite">
          <div class="card-header-elite">
            <h3>{{ currentStandardName }}</h3>
            <span class="status-badge" :class="statusBadgeClass">{{ resultStatusText }}</span>
          </div>
          <div class="chart-container">
            <el-progress type="dashboard" :percentage="score" :color="colors" :stroke-width="12" />
            <div class="chart-info">
              <span class="count">{{ passedCount }} / {{ findings.length }}</span>
              <span class="label">检查项通过率</span>
            </div>
          </div>
        </div>
      </el-col>
      <el-col :span="8">
        <div class="bento-card stats-card-elite">
          <div class="card-header-elite">
            <h3>评估资产</h3>
            <el-select
              v-model="agentId"
              size="small"
              placeholder="选择资产"
              style="width: 170px"
              @change="loadResults"
            >
              <el-option
                v-for="a in assets"
                :key="a.agentId"
                :label="a.hostname || a.agentId"
                :value="a.agentId"
              />
            </el-select>
          </div>
          <div class="chart-container">
            <div class="chart-info">
              <span class="count">{{ assets.length }}</span>
              <span class="label">台资产纳入评估范围</span>
            </div>
          </div>
        </div>
      </el-col>
      <el-col :span="8">
        <div class="bento-card stats-card-elite">
          <div class="card-header-elite">
            <h3>最近评估</h3>
            <span class="status-badge">{{ lastEvaluated }}</span>
          </div>
          <div class="chart-container">
            <div class="chart-info">
              <span class="count">{{ failCount }} / {{ warnCount }}</span>
              <span class="label">不通过 / 待确认</span>
            </div>
          </div>
        </div>
      </el-col>
    </el-row>

    <!-- Detailed Finding Table -->
    <div class="bento-card">
      <div class="card-header-elite border-header">
        <div class="header-left">
          <h3>合规风险项与修复建议 (Findings)</h3>
          <el-input
            v-model="searchQuery"
            placeholder="搜索风险项信息..."
            class="elite-search-input ml-6"
            clearable
          >
            <template #prefix><el-icon><Search /></el-icon></template>
          </el-input>
        </div>
        <div class="header-right">
          <span class="text-muted-xs mr-4">自动评估周期: 24h</span>
          <el-radio-group v-model="filterType" size="small">
            <el-radio-button label="ALL">全部</el-radio-button>
            <el-radio-button label="RISK">高风险</el-radio-button>
          </el-radio-group>
        </div>
      </div>

      <div class="table-wrapper-elite">
        <el-table :data="filteredFindings" class="elite-table no-border-table">
          <el-table-column prop="title" label="检查项/风险说明" min-width="280">
            <template #default="{ row }">
              <div class="finding-title">
                <el-icon :class="row.severity.toLowerCase()"><CircleCheckFilled v-if="row.status === 'PASS'" /><CircleCloseFilled v-else /></el-icon>
                <span>{{ row.title }}</span>
              </div>
            </template>
          </el-table-column>
          
          <el-table-column prop="standards" label="关联标准" width="180">
            <template #default="{ row }">
              <div class="tags-flex">
                <el-tag v-for="tag in row.standards" :key="tag" size="small" effect="plain" class="elite-tag-sm">{{ tag }}</el-tag>
              </div>
            </template>
          </el-table-column>

          <el-table-column prop="suggestion" label="修复路径" min-width="200">
            <template #default="{ row }">
              <span class="text-muted-sm">{{ row.suggestion }}</span>
            </template>
          </el-table-column>

          <el-table-column prop="agentCount" label="受影响资产" width="120" align="center">
            <template #default="{ row }">
              <span class="asset-count" @click="ElMessage.info('资产详情过滤开发中')">{{ row.agentCount }} 台</span>
            </template>
          </el-table-column>

          <el-table-column label="动作" width="120" fixed="right" align="center">
            <template #default="{ row }">
              <el-button link type="primary" class="op-btn" @click="quickFix(row)">一键加固</el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted } from 'vue'
import { 
  Refresh, Download, Search, CircleCheckFilled, 
  CircleCloseFilled, InfoFilled 
} from '@element-plus/icons-vue'
import { ElMessage } from 'element-plus'
import { getComplianceStandards, getComplianceResults } from '@/api/compliance'
import { getAssets } from '@/api/asset'

const searchQuery = ref('')
const filterType = ref('ALL')

const colors = [
  { color: '#EF4444', percentage: 20 },
  { color: '#F59E0B', percentage: 40 },
  { color: '#10B981', percentage: 80 },
  { color: '#4F46E5', percentage: 100 }
]

const assets = ref<any[]>([])
const agentId = ref('')
const standards = ref<any[]>([])
const result = ref<any>(null)
const findings = ref<any[]>([])
const loading = ref(false)

const currentStandard = computed(() =>
  standards.value.find(s => s.id === result.value?.standardId) || standards.value[0]
)

const currentStandardName = computed(() => currentStandard.value?.name || '暂无合规标准')
const score = computed(() => result.value?.score ?? 0)
const passedCount = computed(() => findings.value.filter(f => f.status === 'PASS').length)
const failCount = computed(() => findings.value.filter(f => f.status === 'FAIL').length)
const warnCount = computed(() => findings.value.filter(f => f.status === 'WARNING').length)

const resultStatusText = computed(() => {
  if (!result.value) return '待上报'
  const map: Record<string, string> = {
    PASS: '合规通过', FAIL: '存在不通过项', WARNING: '需人工确认'
  }
  return map[result.value.status] || result.value.status
})

const statusBadgeClass = computed(() => {
  if (!result.value) return ''
  if (result.value.status === 'PASS') return 'success'
  if (result.value.status === 'FAIL') return 'danger'
  return 'warning'
})

const lastEvaluated = computed(() => {
  if (!result.value?.updatedAt) return '尚未上报'
  return String(result.value.updatedAt).replace('T', ' ').slice(0, 16)
})

const filteredFindings = computed(() => {
  let list = findings.value
  if (filterType.value === 'RISK') {
    list = list.filter(f => f.status !== 'PASS')
  }
  if (searchQuery.value) {
    const kw = searchQuery.value
    list = list.filter(f => f.title.includes(kw) || (f.suggestion || '').includes(kw))
  }
  return list
})

async function loadAssets() {
  try {
    const res: any = await getAssets({ page: 1, size: 200 })
    assets.value = res.data?.records || []
    if (!agentId.value && assets.value.length) {
      agentId.value = assets.value[0].agentId
    }
  } catch { /* 拦截器已提示 */ }
}

async function loadStandards() {
  try {
    const res: any = await getComplianceStandards()
    standards.value = res.data || []
  } catch { /* 拦截器已提示 */ }
}

/** 结果由 Agent 上报，进入页面只读最近一次，不在网关侧触发扫描 */
async function loadResults() {
  if (!agentId.value) return
  loading.value = true
  try {
    const res: any = await getComplianceResults(agentId.value)
    const list: any[] = res.data || []
    result.value = list[0] || null

    if (!result.value) {
      findings.value = []
      return
    }

    let details: any[] = []
    try {
      details = JSON.parse(result.value.details || '[]')
    } catch {
      details = []
    }

    findings.value = details.map((d: any) => ({
      title: d.name || d.key,
      status: d.status || 'WARNING',
      severity: d.status === 'FAIL' ? 'HIGH' : (d.status === 'WARNING' ? 'MEDIUM' : 'LOW'),
      standards: [currentStandard.value?.name || '默认标准'],
      suggestion: d.message || '—',
      agentCount: 1
    }))
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

function exportReport() {
  if (!findings.value.length) {
    ElMessage.warning('当前没有可导出的检查结果')
    return
  }
  const header = '检查项,结论,说明\n'
  const rows = findings.value
    .map(f => `"${f.title}","${f.status}","${String(f.suggestion || '').replace(/"/g, '""')}"`)
    .join('\n')
  const blob = new Blob(['\uFEFF' + header + rows], { type: 'text/csv;charset=utf-8' })
  const url = URL.createObjectURL(blob)
  const link = document.createElement('a')
  link.href = url
  link.download = `合规报告-${agentId.value}-${new Date().toISOString().slice(0, 10)}.csv`
  link.click()
  URL.revokeObjectURL(url)
}

function startFullAssessment() {
  if (!agentId.value) {
    ElMessage.warning('请先选择评估资产')
    return
  }
  ElMessage.info('Agent 将在下个检查周期执行，结果自动刷新到本页')
  loadResults()
}

function quickFix(row: any) {
  ElMessage.info(`处理建议：${row.suggestion}`)
}

onMounted(async () => {
  await Promise.all([loadAssets(), loadStandards()])
  await loadResults()
})
</script>

<style scoped>
.page-header-elite { padding: 32px; }
.header-main { display: flex; justify-content: space-between; align-items: center; }

.stats-card-elite { padding: 24px; }
.card-header-elite { display: flex; justify-content: space-between; align-items: flex-start; margin-bottom: 32px; }
.status-badge { font-size: 11px; font-weight: 800; background: var(--bg-pale); padding: 4px 12px; border-radius: 20px; color: var(--text-muted); }
.status-badge.success { color: #10B981; background: rgba(16, 185, 129, 0.08); }
.status-badge.warning { color: #F59E0B; background: rgba(245, 158, 11, 0.08); }
.status-badge.danger { color: #EF4444; background: rgba(239, 68, 68, 0.08); }

.chart-container { display: flex; flex-direction: column; align-items: center; justify-content: center; position: relative; }
.chart-info { position: absolute; top: 50%; transform: translateY(-30%); display: flex; flex-direction: column; align-items: center; }
.chart-info .count { font-size: 20px; font-weight: 800; color: var(--text-primary); }
.chart-info .label { font-size: 10px; color: var(--text-muted); font-weight: 600; text-transform: uppercase; margin-top: 4px; }

.border-header { padding: 24px 32px; border-bottom: 1px solid var(--card-border); display: flex; justify-content: space-between; align-items: center; }
.header-left { display: flex; align-items: center; }
.elite-search-input :deep(.el-input__wrapper) { background: var(--bg-pale) !important; border-radius: 12px !important; width: 240px; }

.table-wrapper-elite { padding: 12px 16px; }
.finding-title { display: flex; align-items: center; gap: 12px; font-weight: 700; color: var(--text-primary); font-size: 14px; }
.finding-title .high { color: #EF4444; }
.finding-title .critical { color: #B91C1C; }
.finding-title .low { color: #10B981; }

.tags-flex { display: flex; flex-wrap: wrap; gap: 4px; }
.elite-tag-sm { font-size: 10px; font-weight: 700; border-radius: 4px; }

.text-muted-sm { font-size: 13px; color: var(--text-muted); }
.text-muted-xs { font-size: 11px; color: var(--text-muted); font-weight: 600; }

.asset-count { cursor: pointer; color: var(--primary-color); font-weight: 800; text-decoration: underline; text-underline-offset: 4px; }
.op-btn { font-weight: 800; font-size: 13px; }
</style>
