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

    <!-- 合规统计 Bento -->
    <el-row :gutter="24" class="mb-10 stat-row">
      <el-col :span="8">
        <div class="bento-card stat-card">
          <div class="stat-head">
            <span class="stat-title">{{ currentStandardName }}</span>
            <span class="status-badge" :class="statusBadgeClass">{{ resultStatusText }}</span>
          </div>
          <div class="stat-body">
            <el-progress
              type="dashboard"
              :percentage="score"
              :color="colors"
              :width="128"
              :stroke-width="10"
              :show-text="false"
            />
            <div class="gauge-center">
              <span class="gauge-value">{{ score }}<i>%</i></span>
              <span class="gauge-label">{{ passedCount }} / {{ findings.length }} 项通过</span>
            </div>
          </div>
        </div>
      </el-col>
      <el-col :span="8">
        <div class="bento-card stat-card">
          <div class="stat-head">
            <span class="stat-title">评估资产</span>
            <el-select
              v-model="agentId"
              size="small"
              placeholder="选择资产"
              class="stat-select"
              filterable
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
          <div class="stat-body">
            <div class="metric">
              <span class="metric-value">{{ assets.length }}</span>
              <span class="metric-label">台资产纳入评估范围</span>
            </div>
          </div>
          <!-- 单位要素：合规结论必须能对上「哪个单位」，否则报告没法按组织下发整改 -->
          <div class="stat-foot">
            <span class="foot-label">所属单位</span>
            <span class="foot-value" :title="currentAssetUnit">{{ currentAssetUnit }}</span>
          </div>
        </div>
      </el-col>
      <el-col :span="8">
        <div class="bento-card stat-card">
          <div class="stat-head">
            <span class="stat-title">最近评估</span>
            <span class="stat-time">{{ lastEvaluated }}</span>
          </div>
          <div class="stat-body">
            <div class="metric-row">
              <div class="metric-col">
                <span class="metric-value danger">{{ failCount }}</span>
                <span class="metric-label">不通过</span>
              </div>
              <span class="metric-divider"></span>
              <div class="metric-col">
                <span class="metric-value warning">{{ warnCount }}</span>
                <span class="metric-label">待确认</span>
              </div>
            </div>
          </div>
        </div>
      </el-col>
    </el-row>

    <!-- 详细检查项 -->
    <div class="bento-card">
      <div class="card-header-elite border-header">
        <div class="header-left">
          <h3>合规风险项与修复建议 (Findings)</h3>
        </div>
        <div class="header-right">
          <span class="text-muted-xs mr-4">自动评估周期: 24h</span>
        </div>
      </div>

      <!-- 统一查询条：条件覆盖本表要素（检查项/修复建议、结论、严重级） -->
      <div class="filter-inline">
        <FilterBar
          :fields="filterFields"
          v-model="filters"
          @search="onSearch"
          @reset="onReset"
        />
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
              <span class="asset-count" @click="goAssets">{{ row.agentCount }} 台</span>
            </template>
          </el-table-column>

          <el-table-column label="动作" width="132" fixed="right" align="center">
            <template #default="{ row }">
              <el-button
                size="small"
                type="primary"
                class="fix-btn"
                :disabled="row.status === 'PASS'"
                @click="quickFix(row)"
              >
                一键加固
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import {
  Refresh, Download, Search, CircleCheckFilled,
  CircleCloseFilled, InfoFilled
} from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { notify } from '@/components/feedback/toastStore'
import { getComplianceStandards, getComplianceResults } from '@/api/compliance'
import { getAssets } from '@/api/asset'
import FilterBar, { type FilterField } from '@/components/common/FilterBar.vue'

const router = useRouter()

/**
 * 查询条件：作用在「检查项明细」这一层。
 *
 * 合规页的数据不是一张独立业务表，而是某台资产某次评估 result.details 的展开，
 * 所以条件只能在这一层筛（服务端没有可下推的查询接口），
 * 但仍统一走 FilterBar —— 保证「查询区长什么样、怎么回显、怎么重置」与其他列表一致。
 */
const filters = reactive({ keyword: '', status: '', severity: '' })

const filterFields: FilterField[] = [
  { key: 'keyword', label: '检查项', placeholder: '风险名称 或 修复建议', width: 220 },
  {
    key: 'status',
    label: '评估结论',
    type: 'select',
    width: 130,
    placeholder: '全部结论',
    options: [
      { label: '通过', value: 'PASS' },
      { label: '不通过', value: 'FAIL' },
      { label: '待确认', value: 'WARNING' },
    ],
    display: (v: any) => statusText(String(v)),
  },
  {
    key: 'severity',
    label: '严重级',
    type: 'select',
    width: 120,
    placeholder: '全部',
    options: [
      { label: '高危', value: 'HIGH' },
      { label: '中危', value: 'MEDIUM' },
      { label: '低危', value: 'LOW' },
    ],
    display: (v: any) => severityText(String(v)),
  },
]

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

function statusText(status: string) {
  const map: Record<string, string> = { PASS: '通过', FAIL: '不通过', WARNING: '待确认' }
  return map[status] || status
}

function severityText(sev: string) {
  const map: Record<string, string> = { HIGH: '高危', MEDIUM: '中危', LOW: '低危' }
  return map[sev] || sev
}

/** 当前评估资产的单位路径。合规报告要能对上组织，否则整改无法按单位下发 */
const currentAssetUnit = computed(() => {
  const a: any = assets.value.find((x: any) => x.agentId === agentId.value)
  if (!a) return '未选择资产'
  const parts = [a.unitLevel1, a.unitLevel2, a.department].filter(
    (x: any) => x && String(x).trim() && String(x).trim() !== '-'
  )
  return parts.length ? parts.join(' / ') : '未登记单位'
})

/** 点查询：条件在本层生效，不需要回后端重取 */
function onSearch() {
  /* filteredFindings 是 computed，条件变化即重算 */
}

function onReset() {
  filters.keyword = ''
  filters.status = ''
  filters.severity = ''
}

const filteredFindings = computed(() => {
  let list = findings.value
  if (filters.status) {
    list = list.filter((f: any) => f.status === filters.status)
  }
  if (filters.severity) {
    list = list.filter((f: any) => f.severity === filters.severity)
  }
  const kw = filters.keyword.trim()
  if (kw) {
    list = list.filter(
      (f: any) => String(f.title || '').includes(kw) || String(f.suggestion || '').includes(kw)
    )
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
    notify.warning('当前没有可导出的检查结果')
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
    notify.warning('请先选择评估资产')
    return
  }
  // 注意措辞：这里只是把「已发生的检查结果」重新拉一遍，
  // 并没有触发新的检查任务（合规检查由探针按周期自行执行）。
  // 原来写"结果自动刷新到本页"是一个做不到的承诺——代码里没有轮询，
  // 用户等十分钟会发现页面还是旧结果。
  notify.info('已重新拉取当前已有结果', '合规检查由 Agent 按检查周期自动执行，本页不会实时刷新')
  loadResults()
}

function quickFix(row: any) {
  ElMessageBox.alert(row.suggestion || '暂无该检查项的自动修复建议', `一键加固 · ${row.title}`, {
    confirmButtonText: '知道了',
    customClass: 'elite-dialog'
  })
}

/** 受影响资产：跳到资产台账，由用户自行按主机名定位 */
function goAssets() {
  router.push('/assets')
}

onMounted(async () => {
  await Promise.all([loadAssets(), loadStandards()])
  await loadResults()
})
</script>

<style scoped>
.page-header-elite { padding: 28px 32px; }
.header-main {
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 24px;
  flex-wrap: wrap;
}
.title-section { min-width: 0; }

.stats-card-elite { padding: 24px; }

/* 三张统计卡等高：el-row 是 flex 容器，给 card 撑满列高，
   内容走正常文档流，不再用 absolute 把文字悬浮在父容器外 */
.stat-row .el-col { display: flex; }
.stat-card { flex: 1; display: flex; flex-direction: column; min-height: 200px; }

.stat-head {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  gap: 12px;
  min-height: 38px;
}

.stat-title {
  font-size: 15px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1.4;
  letter-spacing: -0.01em;
  display: -webkit-box;
  -webkit-line-clamp: 2;
  -webkit-box-orient: vertical;
  overflow: hidden;
  word-break: break-word;
}

.stat-time {
  flex-shrink: 0;
  font-size: 11px;
  font-weight: 700;
  color: var(--text-muted);
  white-space: nowrap;
  padding-top: 3px;
}

.stat-select { width: 150px; flex-shrink: 0; }

.status-badge {
  flex-shrink: 0;
  white-space: nowrap;
  font-size: 11px;
  font-weight: 800;
  background: var(--bg-pale);
  padding: 4px 12px;
  border-radius: 20px;
  color: var(--text-muted);
}
.status-badge.success { color: #10B981; background: rgba(16, 185, 129, 0.08); }
.status-badge.warning { color: #F59E0B; background: rgba(245, 158, 11, 0.08); }
.status-badge.danger { color: #EF4444; background: rgba(239, 68, 68, 0.08); }

.stat-body {
  flex: 1;
  position: relative;
  display: flex;
  align-items: center;
  justify-content: center;
  padding-top: 8px;
}

/* 仪表盘中心数值：absolute 但父容器已由 el-progress 撑开且有 min-height */
.gauge-center {
  position: absolute;
  inset: 0;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  pointer-events: none;
}
.gauge-value {
  font-size: 25px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1;
  letter-spacing: -0.03em;
}
.gauge-value i {
  font-style: normal;
  font-size: 12px;
  font-weight: 700;
  color: var(--text-muted);
  margin-left: 1px;
}
.gauge-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-muted);
  margin-top: 7px;
  white-space: nowrap;
}

.metric { display: flex; flex-direction: column; align-items: center; }
.metric-value {
  font-size: 42px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1;
  letter-spacing: -0.04em;
}
.metric-value.danger { color: #EF4444; }
.metric-value.warning { color: #F59E0B; }
.metric-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-muted);
  margin-top: 10px;
  white-space: nowrap;
}

.metric-row { display: flex; align-items: center; gap: 30px; }
.metric-col { display: flex; flex-direction: column; align-items: center; }
.metric-divider { width: 1px; height: 46px; background: var(--card-border); }

.border-header {
  padding: 20px 32px;
  border-bottom: 1px solid var(--card-border);
  display: flex;
  justify-content: space-between;
  align-items: center;
  gap: 16px;
  flex-wrap: wrap;
}
.header-left { display: flex; align-items: center; gap: 12px; flex-wrap: wrap; }
.header-right { display: flex; align-items: center; gap: 8px; }
.elite-search-input :deep(.el-input__wrapper) { background: var(--bg-pale) !important; border-radius: 12px !important; }
.elite-search-input { width: 240px; }

.table-wrapper-elite { padding: 8px 16px 16px; }

/* 统一查询条：紧贴表头下方，左右留白与表体对齐 */
.filter-inline {
  padding: 0 32px 4px;
  border-bottom: 1px solid var(--card-border);
}

/* 统计卡底部单位条：资产卡多一行「所属单位」，用上边线与其他卡内容区分 */
.stat-foot {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: auto;
  padding-top: 10px;
  border-top: 1px dashed var(--card-border);
  min-width: 0;
}
.foot-label {
  flex-shrink: 0;
  font-size: 11px;
  font-weight: 700;
  color: var(--text-muted);
}
.foot-value {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.finding-title { display: flex; align-items: center; gap: 10px; font-weight: 700; color: var(--text-primary); font-size: 13px; }
.finding-title .high { color: #EF4444; }
.finding-title .critical { color: #B91C1C; }
.finding-title .medium { color: #F59E0B; }
.finding-title .low { color: #10B981; }

.tags-flex { display: flex; flex-wrap: wrap; gap: 4px; }
.elite-tag-sm { font-size: 10px; font-weight: 700; border-radius: 4px; }

.text-muted-sm { font-size: 12px; color: var(--text-muted); line-height: 1.5; }
.text-muted-xs { font-size: 11px; color: var(--text-muted); font-weight: 600; }

.asset-count { cursor: pointer; color: var(--primary-color); font-weight: 800; text-decoration: underline; text-underline-offset: 3px; }
.asset-count:hover { opacity: 0.75; }

/* 一键加固：小尺寸实心按钮，白字压在 #4F46E5 上对比度 6.3:1 */
.fix-btn { font-weight: 700 !important; min-width: 84px; }
.fix-btn.is-disabled { opacity: 0.4; box-shadow: none !important; }
</style>
