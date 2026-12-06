<template>
  <div class="page-main">
    <!-- Elite Header & Filters -->
    <div class="bento-card page-header-elite mb-10 entrance-stagger" style="--delay: 0.1s">
      <div class="header-main">
        <div class="title-section">
          <div class="title-with-dot">
            <span class="pulse-dot warning"></span>
            <h3>威胁告警中心</h3>
          </div>
          <p class="subtitle-elite">实时监控、分析并响应全网威胁事件</p>
        </div>
        <div class="header-actions">
          <el-button type="primary" plain class="elite-button" @click="loadData">
            <el-icon><Refresh /></el-icon> 刷新事件
          </el-button>
        </div>
      </div>
      
      <div class="divider-elite"></div>

      <el-form :inline="true" class="elite-filter-form">
        <el-form-item label="威胁级别">
          <el-select v-model="filters.level" placeholder="所有级别" clearable class="elite-select">
            <el-option label="严重" value="CRITICAL" />
            <el-option label="高危" value="HIGH" />
            <el-option label="中危" value="MEDIUM" />
            <el-option label="低危" value="LOW" />
          </el-select>
        </el-form-item>
        <el-form-item label="责任人">
          <el-input v-model="filters.responsiblePerson" placeholder="搜索责任人" clearable class="elite-input" style="width: 140px;" />
        </el-form-item>
        <el-form-item label="所属单位">
          <el-input v-model="filters.unit" placeholder="搜索单位" clearable class="elite-input" style="width: 160px;" />
        </el-form-item>
        <el-form-item label="处理状态">
          <el-select v-model="filters.status" placeholder="所有状态" clearable class="elite-select" style="width: 120px;">
            <el-option label="待处理" value="NEW" />
            <el-option label="进行中" value="ACKNOWLEDGED" />
            <el-option label="已闭环" value="RESOLVED" />
          </el-select>
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="loadData" class="elite-button">查询</el-button>
          <el-button @click="resetFilters" class="elite-button secondary">重置</el-button>
        </el-form-item>
      </el-form>
    </div>

    <!-- Alert Table (Elite Bento) -->
    <div class="bento-card entrance-stagger" style="--delay: 0.2s">
      <div class="card-header-elite border-header">
        <div class="header-labels">
          <h3>事件响应列表</h3>
          <span class="count-badge">共 {{ total }} 个记录</span>
        </div>
      </div>

      <div class="table-wrapper-elite">
        <el-table :data="alerts" v-loading="loading" class="elite-table no-border-table">
          <el-table-column prop="title" label="威胁事件名称" min-width="240">
            <template #default="{ row }">
              <div class="event-title-cell">
                <span class="event-title-text">{{ row.title }}</span>
                <span class="event-id-sub">{{ row.threatType }}</span>
              </div>
            </template>
          </el-table-column>
          
          <el-table-column prop="level" label="危险指数" width="120">
            <template #default="{ row }">
              <div class="severity-pill" :class="row.level.toLowerCase()">
                <span class="severity-indicator"></span>
                {{ levelLabel(row.level) }}
              </div>
            </template>
          </el-table-column>

          <el-table-column prop="status" label="响应状态" width="120">
            <template #default="{ row }">
              <el-tag :type="statusTagType(row.status)" effect="light" class="elite-tag">
                {{ statusLabel(row.status) }}
              </el-tag>
            </template>
          </el-table-column>

          <el-table-column prop="agentId" label="受影响端点" width="180">
            <template #default="{ row }">
              <span class="text-primary-bold-sm">{{ row.hostname || row.agentId?.substring(0, 12) }}</span>
            </template>
          </el-table-column>

          <el-table-column prop="unit" label="所属单位" width="140" show-overflow-tooltip />
          <el-table-column prop="responsiblePerson" label="责任人" width="100" />

          <el-table-column prop="createdAt" label="发现时间" width="180" />

          <el-table-column label="管理操作" width="120" fixed="right" align="center">
            <template #default="{ row }">
              <div class="action-icons">
                <el-tooltip content="情报详情分析" placement="top">
                  <el-button circle size="small" @click="showDetail(row)">
                    <el-icon><Monitor /></el-icon>
                  </el-button>
                </el-tooltip>
                <el-dropdown trigger="click" class="ml-2">
                  <el-tooltip content="更多处置动作" placement="top">
                    <el-button circle size="small">
                      <el-icon><MoreFilled /></el-icon>
                    </el-button>
                  </el-tooltip>
                  <template #dropdown>
                    <el-dropdown-menu class="elite-dropdown-menu">
                      <el-dropdown-item v-if="row.status === 'NEW'" @click="handleAlert(row.id, 'ACKNOWLEDGED')">
                        <el-icon><Check /></el-icon>标记已读
                      </el-dropdown-item>
                      <el-dropdown-item v-if="row.status !== 'RESOLVED'" @click="handleAlert(row.id, 'RESOLVED')">
                        <el-icon><Select /></el-icon>标记已解决
                      </el-dropdown-item>
                      <el-dropdown-item class="text-danger" @click="handleAlert(row.id, 'IGNORED')">
                        <el-icon><Warning /></el-icon>误报忽略
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="pagination-container">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          :total="total"
          :page-sizes="[20, 50, 100]"
          layout="total, sizes, prev, pager, next"
          class="elite-pagination"
          @change="loadData"
        />
      </div>
    </div>

    <!-- Alert Detail (Elite) -->
    <el-dialog v-model="dialogVisible" title="告警情报详情" width="680px" class="elite-dialog">
      <template v-if="currentAlert">
        <div class="elite-detail-content">
          <div class="detail-hero" :class="currentAlert.level.toLowerCase()">
            <el-icon size="40"><WarningFilled /></el-icon>
            <div class="hero-info">
              <h4>{{ currentAlert.title }}</h4>
              <p>{{ currentAlert.agentId }} - {{ currentAlert.threatType }}</p>
            </div>
          </div>
          
          <el-descriptions :column="2" class="mt-6 elite-descriptions">
            <el-descriptions-item label="严重级别">
              <div class="severity-pill mini" :class="currentAlert.level.toLowerCase()">{{ levelLabel(currentAlert.level) }}</div>
            </el-descriptions-item>
            <el-descriptions-item label="当前状态">{{ statusLabel(currentAlert.status) }}</el-descriptions-item>
            <el-descriptions-item label="发现时间" :span="2">{{ currentAlert.createdAt }}</el-descriptions-item>
            <el-descriptions-item label="威胁描述" :span="2">
              <div class="description-box">{{ currentAlert.description }}</div>
            </el-descriptions-item>
          </el-descriptions>

          <!-- 证据明细：直接渲染 alert.raw_event，避免详情只剩一句固定文案 -->
          <div class="evidence-block mt-6">
            <div class="evidence-title">
              <el-icon><Document /></el-icon>
              <span>证据明细</span>
              <el-tag v-if="findings.length" size="small" type="warning" effect="plain">
                {{ findings.length }} 项异常
              </el-tag>
            </div>

            <div v-if="detailLoading" class="evidence-empty">正在读取原始事件…</div>

            <template v-else-if="rawEventObj">
              <!-- 取证报告：把 isSuspicious 的条目抽出来，这是"具体日志"的核心 -->
              <div v-if="findings.length" class="evidence-section">
                <div class="evidence-section-title">异常条目</div>
                <div v-for="(f, i) in findings" :key="i" class="finding-item">
                  <span class="finding-dim">{{ f.dim }}</span>
                  <div class="finding-body">
                    <div class="finding-name">{{ f.name }}</div>
                    <div v-if="f.desc" class="finding-desc">{{ f.desc }}</div>
                  </div>
                </div>
                <div v-if="findingsTruncated" class="evidence-more">
                  共 {{ findingsTotal }} 项，已展示前 {{ findings.length }} 项，完整内容见下方原始 JSON
                </div>
              </div>

              <!-- 运行时告警：命令行/进程/用户等关键字段 -->
              <el-descriptions v-if="eventFacts.length" :column="1" size="small" border class="fact-table">
                <el-descriptions-item v-for="f in eventFacts" :key="f.label" :label="f.label">
                  <span class="fact-value">{{ f.value }}</span>
                </el-descriptions-item>
              </el-descriptions>

              <el-collapse class="raw-collapse mt-3">
                <el-collapse-item title="原始事件 JSON" name="raw">
                  <pre class="raw-json">{{ rawJson }}</pre>
                </el-collapse-item>
              </el-collapse>
            </template>

            <div v-else class="evidence-empty">
              该告警未携带原始事件数据（历史数据或 Agent 未上报 rawEvent），仅能依据上方描述判断。
            </div>
          </div>
        </div>
      </template>
      <template #footer>
        <div class="dialog-footer">
          <el-button @click="dialogVisible = false">关闭</el-button>
          <el-button type="primary" :loading="triggering" @click="handleForensics">
            <el-icon class="mr-1"><Aim /></el-icon>
            调查取证
          </el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import { getAlerts, getAlertDetail, updateAlertStatus } from '@/api/alert'
import { triggerForensics } from '@/api/asset'
import {
  parseRawEvent, extractEventFacts, extractForensicsFindings, FINDING_MAX,
  type RawEvent,
} from '@/utils/alertEvidence'
import { 
  Refresh, ArrowDown, Check, Select, Warning, 
  WarningFilled, Monitor, MoreFilled, Document, Aim
} from '@element-plus/icons-vue'
import { ElMessage, ElNotification } from 'element-plus'

const alerts = ref<any[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)
const loading = ref(false)
const dialogVisible = ref(false)
const currentAlert = ref<any>(null)
const detailLoading = ref(false)
const triggering = ref(false)

/** rawEvent 解析逻辑集中在 utils/alertEvidence，便于单测与复用 */
const rawEventObj = computed<RawEvent | null>(() => parseRawEvent(currentAlert.value?.rawEvent))

const rawJson = computed(() => {
  const o = rawEventObj.value
  return o ? JSON.stringify(o, null, 2) : String(currentAlert.value?.rawEvent || '')
})

const eventFacts = computed(() => extractEventFacts(rawEventObj.value))

const findingsAll = computed(() => extractForensicsFindings(rawEventObj.value))
const findings = computed(() => findingsAll.value.slice(0, FINDING_MAX))
const findingsTotal = computed(() => findingsAll.value.length)
const findingsTruncated = computed(() => findingsTotal.value > FINDING_MAX)

function showDetail(row: any) {
  currentAlert.value = row
  dialogVisible.value = true
  // 列表接口为了体积可能不带 rawEvent，打开时补一次详情
  detailLoading.value = true
  getAlertDetail(row.id)
    .then((res: any) => {
      if (res?.code === 200 && res.data) currentAlert.value = res.data
    })
    .catch(() => { /* 失败则沿用列表行数据 */ })
    .finally(() => { detailLoading.value = false })
}

/** 下发 INTRUSION_SCAN 指令，报告随后可在「资产详情 → 入侵排查」查看 */
async function handleForensics() {
  const agentId = currentAlert.value?.agentId
  if (!agentId) {
    ElMessage.warning('该告警缺少终端标识，无法下发取证指令')
    return
  }
  triggering.value = true
  try {
    const res: any = await triggerForensics(agentId)
    if (res?.code === 200) {
      ElNotification({
        title: '取证指令已下发',
        message: `终端 ${agentId} 将执行深度排查，通常 30–60 秒完成，报告在「资产管理 → 该终端 → 入侵排查」查看。`,
        type: 'success',
        duration: 8000,
      })
      dialogVisible.value = false
    }
  } catch {
    /* 错误提示由请求拦截器统一处理 */
  } finally {
    triggering.value = false
  }
}

const filters = reactive({ 
  level: '', 
  status: '', 
  threatType: '',
  unit: '',
  responsiblePerson: ''
})

onMounted(() => loadData())

async function loadData() {
  loading.value = true
  try {
    const res = await getAlerts({ page: page.value, size: pageSize.value, ...filters })
    alerts.value = res.data?.records || []
    total.value = res.data?.total || 0
  } catch { /* empty */ } finally {
    loading.value = false
  }
}

function resetFilters() {
  filters.level = ''
  filters.status = ''
  filters.threatType = ''
  loadData()
}

async function handleAlert(id: string, status: string) {
  try {
    await updateAlertStatus(id, { status, operator: localStorage.getItem('username') || '' })
    ElMessage.success('状态已成功更新')
    loadData()
  } catch { /* error handled by interceptor */ }
}

function levelLabel(level: string) {
  const map: Record<string, string> = { CRITICAL: '严重', HIGH: '高危', MEDIUM: '中危', LOW: '低危' }
  return map[level] || level
}

function statusTagType(status: string) {
  const map: Record<string, string> = { NEW: 'danger', ACKNOWLEDGED: 'warning', RESOLVED: 'success', IGNORED: 'info' }
  return map[status] || 'info'
}

function statusLabel(status: string) {
  const map: Record<string, string> = { NEW: '待处理', ACKNOWLEDGED: '分析中', RESOLVED: '已闭环', IGNORED: '已忽略' }
  return map[status] || status
}
</script>

<style scoped>
.page-header-elite {
  padding: 32px;
}

.header-main {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 24px;
}

.subtitle-elite {
  margin: 8px 0 0 0;
  color: var(--text-muted);
  font-size: 14px;
}

.elite-filter-form {
  margin-top: 24px;
}

.elite-filter-form :deep(.el-form-item__label) {
  color: var(--text-primary);
  font-weight: 600;
  font-size: 13px;
}

.elite-select :deep(.el-input__wrapper) {
  background: var(--bg-pale) !important;
  border-radius: 12px !important;
  box-shadow: none !important;
}

.border-header {
  padding: 24px 32px;
  border-bottom: 1px solid var(--card-border);
}

.header-labels {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.count-badge {
  font-size: 12px;
  color: var(--text-muted);
  font-weight: 600;
  background: var(--bg-pale);
  padding: 4px 12px;
  border-radius: 20px;
}

.table-wrapper-elite {
  padding: 0 16px;
}

.event-title-cell {
  display: flex;
  flex-direction: column;
}

.event-title-text {
  font-weight: 700;
  color: var(--text-primary);
}

.event-id-sub {
  font-size: 12px;
  color: var(--text-muted);
  font-family: monospace;
}

.severity-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 14px;
  border-radius: 20px;
  font-size: 12px;
  font-weight: 700;
}

.severity-indicator {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.severity-pill.critical { background: #FEF2F2; color: #DC2626; }
.severity-pill.critical .severity-indicator { background: #DC2626; box-shadow: 0 0 8px rgba(220, 38, 38, 0.5); }

.severity-pill.high { background: #FFF7ED; color: #EA580C; }
.severity-pill.high .severity-indicator { background: #EA580C; }

.severity-pill.medium { background: #EFF6FF; color: #2563EB; }
.severity-pill.medium .severity-indicator { background: #2563EB; }

.severity-pill.low { background: #F8FAFC; color: #64748B; }
.severity-pill.low .severity-indicator { background: #64748B; }

.severity-pill.mini { padding: 4px 10px; font-size: 11px; }

.action-icons {
  display: flex;
  justify-content: center;
  align-items: center;
}

.table-ops {
  display: flex;
  align-items: center;
}

.op-btn { font-weight: 700; font-size: 13px; }

.pagination-container {
  padding: 24px 32px;
  display: flex;
  justify-content: flex-end;
}

.elite-detail-content {
  padding: 8px 0;
}

.detail-hero {
  display: flex;
  align-items: center;
  gap: 20px;
  padding: 24px;
  border-radius: 16px;
  margin-bottom: 24px;
}

.detail-hero.critical { background: linear-gradient(135deg, #FEF2F2, #FEE2E2); color: #991B1B; }
.detail-hero.high { background: linear-gradient(135deg, #FFF7ED, #FFEDD5); color: #9A3412; }
.detail-hero.medium { background: linear-gradient(135deg, #EFF6FF, #DBEAFE); color: #1E40AF; }

.hero-info h4 { margin: 0; font-size: 18px; font-weight: 800; }
.hero-info p { margin: 4px 0 0 0; opacity: 0.8; font-size: 13px; }

.description-box {
  background: var(--bg-pale);
  padding: 16px;
  border-radius: 12px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--text-primary);
}

:deep(.elite-descriptions .el-descriptions__label) {
  color: var(--text-muted);
  font-weight: 600;
}

:deep(.elite-descriptions .el-descriptions__content) {
  color: var(--text-primary);
  font-weight: 700;
}

/* ---------- 证据明细 ---------- */
.evidence-block {
  border: 1px solid var(--card-border);
  border-radius: 14px;
  padding: 16px;
  background: var(--bg-pale);
  max-height: 340px;
  overflow-y: auto;
}

.evidence-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
  margin-bottom: 12px;
}

.evidence-title .el-icon {
  color: var(--primary-color, #4f46e5);
}

.evidence-empty {
  font-size: 13px;
  color: var(--text-muted);
  line-height: 1.6;
  padding: 8px 0;
}

.evidence-section {
  margin-bottom: 12px;
}

.evidence-section-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
  letter-spacing: .3px;
  margin-bottom: 8px;
}

.finding-item {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  padding: 8px 10px;
  margin-bottom: 6px;
  background: #fff;
  border-radius: 10px;
  font-size: 13px;
}

.finding-dim {
  flex-shrink: 0;
  padding: 1px 8px;
  border-radius: 6px;
  background: #fef3c7;
  color: #b45309;
  font-size: 12px;
  white-space: nowrap;
}

.finding-body {
  min-width: 0;
}

.finding-name {
  color: var(--text-primary);
  font-weight: 600;
  word-break: break-all;
  line-height: 1.5;
}

.finding-desc {
  color: var(--text-muted);
  font-size: 12px;
  margin-top: 2px;
  word-break: break-all;
}

.evidence-more {
  font-size: 12px;
  color: var(--text-muted);
  padding: 4px 2px;
}

.fact-table {
  background: #fff;
  border-radius: 10px;
  overflow: hidden;
}

.fact-value {
  word-break: break-all;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 12px;
}

:deep(.raw-collapse .el-collapse-item__header) {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-muted);
  background: transparent;
}

:deep(.raw-collapse .el-collapse-item__wrap) {
  background: transparent;
}

.raw-json {
  margin: 0;
  max-height: 240px;
  overflow: auto;
  background: #0f172a;
  color: #e2e8f0;
  padding: 12px;
  border-radius: 10px;
  font-size: 12px;
  line-height: 1.6;
  font-family: 'JetBrains Mono', Consolas, monospace;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
