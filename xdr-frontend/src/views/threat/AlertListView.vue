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
        <el-form-item label="关键词">
          <el-input
            v-model="filters.keyword"
            placeholder="标题 / 描述 / 终端 / IP"
            clearable
            class="elite-input filter-kw"
            @keyup.enter="search"
          />
        </el-form-item>
        <el-form-item label="威胁级别">
          <el-select v-model="filters.level" placeholder="所有级别" clearable class="elite-select">
            <el-option label="严重" value="CRITICAL" />
            <el-option label="高危" value="HIGH" />
            <el-option label="中危" value="MEDIUM" />
            <el-option label="低危" value="LOW" />
          </el-select>
        </el-form-item>
        <el-form-item label="处理状态">
          <el-select v-model="filters.status" placeholder="所有状态" clearable class="elite-select" style="width: 120px;">
            <el-option label="待处理" value="NEW" />
            <el-option label="进行中" value="ACKNOWLEDGED" />
            <el-option label="已闭环" value="RESOLVED" />
            <el-option label="已忽略" value="IGNORED" />
          </el-select>
        </el-form-item>
        <el-form-item label="告警类型">
          <el-select v-model="filters.threatType" placeholder="所有类型" clearable class="elite-select" style="width: 150px;">
            <el-option v-for="t in THREAT_TYPES" :key="t.value" :label="t.label" :value="t.value" />
          </el-select>
        </el-form-item>
        <el-form-item label="受影响终端">
          <el-input
            v-model="filters.ipAddress"
            placeholder="IP 或网段"
            clearable
            class="elite-input"
            style="width: 150px;"
            @keyup.enter="search"
          />
        </el-form-item>
        <el-form-item label="所属单位">
          <el-input
            v-model="filters.unit"
            placeholder="任一级单位名称"
            clearable
            class="elite-input"
            style="width: 160px;"
            @keyup.enter="search"
          />
        </el-form-item>
        <el-form-item label="责任人">
          <el-input
            v-model="filters.responsiblePerson"
            placeholder="搜索责任人"
            clearable
            class="elite-input"
            style="width: 130px;"
            @keyup.enter="search"
          />
        </el-form-item>
        <el-form-item label="发现时间">
          <el-date-picker
            v-model="timeRange"
            type="datetimerange"
            range-separator="至"
            start-placeholder="开始时间"
            end-placeholder="结束时间"
            format="YYYY-MM-DD HH:mm:ss"
            value-format="YYYY-MM-DDTHH:mm:ss"
            :shortcuts="TIME_SHORTCUTS"
            class="elite-date-range"
          />
        </el-form-item>
        <el-form-item>
          <el-button type="primary" @click="search" class="elite-button">查询</el-button>
          <el-button @click="resetFilters" class="elite-button secondary">重置</el-button>
        </el-form-item>
      </el-form>

      <!-- 生效条件回显：用户改了输入框但没点查询时，能看出"当前结果按什么条件筛的" -->
      <div v-if="activeChips.length" class="active-filters">
        <span class="active-label">当前条件</span>
        <el-tag
          v-for="c in activeChips"
          :key="c.key"
          closable
          size="small"
          effect="plain"
          class="active-chip"
          @close="clearChip(c.key)"
        >{{ c.label }}</el-tag>
      </div>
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
          <!-- show-overflow-tooltip 让标题单行省略、悬浮看全文：
               允许折行会让每行高度随标题长度参差，十几行列表扫读时很费眼。 -->
          <el-table-column prop="title" label="威胁事件名称" min-width="260" show-overflow-tooltip>
            <template #default="{ row }">
              <div class="event-title-cell">
                <span class="event-title-text">{{ row.title }}</span>
                <span class="event-id-sub">
                  <el-tag size="small" effect="plain" class="type-tag">{{ threatLabel(row.threatType) }}</el-tag>
                  <span class="type-raw">{{ row.threatType }}</span>
                </span>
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

          <el-table-column label="受影响终端" min-width="200">
            <template #default="{ row }">
              <div class="endpoint-cell">
                <span class="endpoint-ip">{{ row.ipAddress || '—' }}</span>
                <span class="endpoint-host">{{ row.hostname || shortAgentId(row.agentId) }}</span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="所属单位" min-width="160" show-overflow-tooltip>
            <template #default="{ row }">
              <span>{{ unitPath(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column label="责任人" width="100">
            <template #default="{ row }">
              <span>{{ row.responsiblePerson || '未登记' }}</span>
            </template>
          </el-table-column>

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
    <el-dialog v-model="dialogVisible" title="告警情报详情" width="860px" class="elite-dialog">
      <template v-if="currentAlert">
        <div class="elite-detail-content">
          <div class="detail-hero" :class="currentAlert.level.toLowerCase()">
            <el-icon size="40"><WarningFilled /></el-icon>
            <div class="hero-info">
              <h4>{{ currentAlert.title }}</h4>
              <p>{{ profile.label }} · {{ currentAlert.agentId }}</p>
            </div>
          </div>

          <!-- 威胁是什么 + 判定依据：先讲清楚"发生了什么、凭什么判定"，再谈证据 -->
          <div class="threat-block mt-6">
            <div class="threat-what">{{ profile.what }}</div>
            <ul v-if="profile.basis.length" class="basis-list">
              <li v-for="(b, i) in profile.basis" :key="i">
                <span class="basis-dot"></span>
                <span>{{ b }}</span>
              </li>
            </ul>
          </div>

          <el-descriptions :column="3" class="mt-4 elite-descriptions">
            <el-descriptions-item label="严重级别">
              <div class="severity-pill mini" :class="currentAlert.level.toLowerCase()">{{ levelLabel(currentAlert.level) }}</div>
            </el-descriptions-item>
            <el-descriptions-item label="当前状态">{{ statusLabel(currentAlert.status) }}</el-descriptions-item>
            <el-descriptions-item label="发现时间">{{ currentAlert.createdAt }}</el-descriptions-item>
          </el-descriptions>

          <!-- 证据明细：按告警类型分别渲染，原始 JSON 收在折叠面板里备查 -->
          <div class="evidence-block mt-6">
            <div class="evidence-title">
              <el-icon><Document /></el-icon>
              <span>证据明细</span>
              <el-tag v-if="currentAlert.threatType === 'BASELINE_VIOLATION' && diffTotal" size="small" type="warning" effect="plain">
                {{ diffTotal }} 项偏差
              </el-tag>
              <el-tag v-else-if="findings.length" size="small" type="warning" effect="plain">
                {{ findings.length }} 项异常
              </el-tag>
            </div>

            <div v-if="detailLoading" class="evidence-empty">正在读取原始事件…</div>

            <template v-else-if="alertEvent">
              <!-- 基线偏差：新增/消失/变更三类，逐条给出名称与定位 -->
              <div v-if="diffRows.length" class="evidence-section">
                <div class="diff-summary">
                  <span class="diff-chip added">新增 {{ diffStat.added }}</span>
                  <span class="diff-chip removed">消失 {{ diffStat.removed }}</span>
                  <span class="diff-chip modified">变更 {{ diffStat.modified }}</span>
                  <span class="diff-hint">条目 = 基线冻结后新出现 / 已消失 / 内容被改动</span>
                </div>
                <el-table :data="diffRows.slice(0, DIFF_MAX)" size="small" class="diff-table" :max-height="260">
                  <el-table-column label="变化" width="78">
                    <template #default="{ row }">
                      <el-tag size="small" :type="row.kind === 'added' ? 'danger' : row.kind === 'removed' ? 'info' : 'warning'" effect="light">
                        {{ row.kind === 'added' ? '新增' : row.kind === 'removed' ? '消失' : '变更' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="name" label="名称" min-width="130" show-overflow-tooltip />
                  <el-table-column prop="path" label="路径 / 协议" min-width="220" show-overflow-tooltip>
                    <template #default="{ row }">
                      <span class="mono">{{ row.path || '-' }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="pid" label="PID" width="80" />
                  <el-table-column v-if="diffHasNote" prop="note" label="变更内容" min-width="160" show-overflow-tooltip>
                    <template #default="{ row }">
                      <span class="mono text-muted-sm">{{ row.note || '-' }}</span>
                    </template>
                  </el-table-column>
                </el-table>
                <div v-if="diffRows.length > 5" class="evidence-more">
                  共 {{ diffRows.length }} 项，表格内可滚动查看{{ diffRows.length > DIFF_MAX ? `（已截取前 ${DIFF_MAX} 项）` : '' }}；完整数据见下方原始 JSON
                </div>
              </div>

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

              <!-- 脚本块等内容型证据：单列一段可读文本 -->
              <div v-if="payloadText" class="evidence-section">
                <div class="evidence-section-title">{{ payloadLabel }}</div>
                <pre class="payload-text">{{ payloadText }}</pre>
              </div>

              <!-- 运行时告警：命令行/进程/用户等关键字段 -->
              <el-descriptions v-if="eventFacts.length" :column="1" size="small" border class="fact-table">
                <el-descriptions-item v-for="f in eventFacts" :key="f.label" :label="f.label">
                  <span class="fact-value">{{ f.value }}</span>
                </el-descriptions-item>
              </el-descriptions>

              <el-collapse v-if="rawJson" class="raw-collapse mt-3">
                <el-collapse-item title="原始事件 JSON（调试用）" name="raw">
                  <pre class="raw-json">{{ rawJson }}</pre>
                </el-collapse-item>
              </el-collapse>
            </template>

            <div v-else class="evidence-empty">
              该告警未携带原始事件数据（历史数据或 Agent 未上报 rawEvent），仅能依据上方判定依据判断。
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
  parseAlertEvent, extractEventFacts, extractForensicsFindings, extractBaselineDiff,
  threatProfile, threatLabel, truncate, FINDING_MAX, DIFF_MAX,
  type AlertEvent,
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

/** 解析逻辑集中在 utils/alertEvidence，这里只负责取值；eventData 已解包 */
const alertEvent = computed<AlertEvent | null>(() => parseAlertEvent(currentAlert.value?.rawEvent))
const threatType = computed(() => String(currentAlert.value?.threatType || ''))

/** 「威胁是什么 + 判定依据」，全部来自事件真实字段 */
const profile = computed(() => threatProfile(threatType.value, alertEvent.value))

/** 原始事件保留原信封结构，供调试查阅 */
const rawJson = computed(() => {
  const raw = currentAlert.value?.rawEvent
  if (!raw) return ''
  if (typeof raw === 'string') {
    try {
      return JSON.stringify(JSON.parse(raw), null, 2)
    } catch {
      return raw
    }
  }
  try {
    return JSON.stringify(raw, null, 2)
  } catch {
    return String(raw)
  }
})

const eventFacts = computed(() => extractEventFacts(alertEvent.value, threatType.value))

const diffAll = computed(() => extractBaselineDiff(alertEvent.value?.data || null))
const diffRows = computed(() => diffAll.value.rows)
const diffStat = computed(() => ({
  added: diffAll.value.added, removed: diffAll.value.removed, modified: diffAll.value.modified,
}))
const diffTotal = computed(() => diffRows.value.length)
const diffHasNote = computed(() => diffRows.value.some(r => !!r.note))

/** 脚本块等内容型证据：超过 400 字符就不在字段表里挤，单独开一块 */
const payloadLabel = computed(() =>
  threatType.value === 'FILELESS' ? '命中的 PowerShell 脚本片段（Agent 截取上报，非完整脚本）' : '详细内容（节选）',
)
const payloadText = computed(() => {
  const d = alertEvent.value?.data || {}
  const text = typeof d.cmd === 'string' ? d.cmd : typeof d.details === 'string' ? d.details : ''
  return text.length > 400 ? truncate(text, 600) : ''
})

const findingsAll = computed(() => extractForensicsFindings(alertEvent.value?.data || null))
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
  keyword: '',
  level: '',
  status: '',
  threatType: '',
  ipAddress: '',
  unit: '',
  responsiblePerson: '',
})

/** 发现时间范围，[开始, 结束]；el-date-picker 未选时为 null */
const timeRange = ref<[string, string] | null>(null)

/** 状态下拉里的 IGNORED 也必须列出来：否则误报忽略后无法回查，等于数据失踪 */
const THREAT_TYPES = [
  { label: '可疑 PowerShell 脚本块', value: 'FILELESS' },
  { label: '入侵痕迹', value: 'INTRUSION_TRACE' },
  { label: '基线偏差', value: 'BASELINE_VIOLATION' },
  { label: '可疑命令执行', value: 'SUSPICIOUS_COMMAND' },
  { label: '命中攻击特征', value: 'SIGNATURE_MATCH' },
  { label: '勒索行为', value: 'RANSOMWARE' },
  { label: '外设管控异常', value: 'USB_POLICY_FAILED' },
]

/**
 * 时间快捷项。
 * 运维排查的两个高频窗口是"今天出了什么事"和"最近一小时内刚报的"，
 * 手点时间选择器在值班场景下太慢。
 */
const TIME_SHORTCUTS = [
  { text: '最近 1 小时', value: () => rangeOf(60 * 60 * 1000) },
  { text: '最近 24 小时', value: () => rangeOf(24 * 60 * 60 * 1000) },
  { text: '最近 7 天', value: () => rangeOf(7 * 24 * 60 * 60 * 1000) },
  { text: '最近 30 天', value: () => rangeOf(30 * 24 * 60 * 60 * 1000) },
]

function rangeOf(ms: number): [Date, Date] {
  const end = new Date()
  return [new Date(end.getTime() - ms), end]
}

/** 本地时间格式化成后端要的 ISO-8601（不带时区后缀，语义即本地时间） */
function localIso(d: Date): string {
  const p = (n: number) => String(n).padStart(2, '0')
  return `${d.getFullYear()}-${p(d.getMonth() + 1)}-${p(d.getDate())}`
    + `T${p(d.getHours())}:${p(d.getMinutes())}:${p(d.getSeconds())}`
}

/**
 * 生效条件回显。
 * 只反映**已提交**的条件，不是输入框的实时状态 —— 用户改了框还没点查询时，
 * 结果集仍是上一次的，回显必须与结果一致，否则会误判"筛选没生效"。
 */
const applied = ref<Record<string, any>>({})

const activeChips = computed(() => {
  const a = applied.value
  const chips: { key: string; label: string }[] = []
  if (a.keyword) chips.push({ key: 'keyword', label: `关键词：${a.keyword}` })
  if (a.level) chips.push({ key: 'level', label: `级别：${levelLabel(a.level)}` })
  if (a.status) chips.push({ key: 'status', label: `状态：${statusLabel(a.status)}` })
  if (a.threatType) chips.push({
    key: 'threatType',
    label: `类型：${THREAT_TYPES.find(t => t.value === a.threatType)?.label || a.threatType}`,
  })
  if (a.ipAddress) chips.push({ key: 'ipAddress', label: `终端：${a.ipAddress}` })
  if (a.unit) chips.push({ key: 'unit', label: `单位：${a.unit}` })
  if (a.responsiblePerson) chips.push({ key: 'responsiblePerson', label: `责任人：${a.responsiblePerson}` })
  if (a.startTime) chips.push({
    key: 'time',
    label: `时间：${a.startTime.replace('T', ' ').slice(0, 16)} ~ ${String(a.endTime).replace('T', ' ').slice(0, 16)}`,
  })
  return chips
})

function clearChip(key: string) {
  if (key === 'time') {
    timeRange.value = null
  } else {
    ;(filters as any)[key] = ''
  }
  search()
}

onMounted(() => loadData())

/** 点"查询"：回到第一页再取数，否则在第 5 页筛选后可能落在空页 */
function search() {
  page.value = 1
  loadData()
}

async function loadData() {
  loading.value = true
  // 组装请求参数：空串一律不传，避免后端把 "" 当成有效条件
  const params: Record<string, any> = { page: page.value, size: pageSize.value }
  for (const [k, v] of Object.entries(filters)) {
    if (typeof v === 'string' && v.trim()) params[k] = v.trim()
  }
  if (timeRange.value && timeRange.value.length === 2) {
    params.startTime = timeRange.value[0]
    params.endTime = timeRange.value[1]
  }
  applied.value = { ...params }

  try {
    const res = await getAlerts(params)
    alerts.value = res.data?.records || []
    total.value = res.data?.total || 0
  } catch { /* empty */ } finally {
    loading.value = false
  }
}

function resetFilters() {
  filters.keyword = ''
  filters.level = ''
  filters.status = ''
  filters.threatType = ''
  filters.ipAddress = ''
  filters.unit = ''
  filters.responsiblePerson = ''
  timeRange.value = null
  page.value = 1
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

/** 端点列只留短 ID，完整 agentId 放 tooltip */
function shortAgentId(agentId?: string) {
  if (!agentId) return '—'
  return agentId.length > 16 ? agentId.slice(0, 16) + '…' : agentId
}

/**
 * 组织全路径：一级 / 二级 / 三级 / 四级，去掉空段。
 * 后端四列独立存储，任一级都可能为空（小单位只登记到一级），
 * 直接拼会出现 "集团 /  / 财务部" 这种空档，必须过滤。
 */
function unitPath(row: any) {
  const parts = [row.unitLevel1, row.unitLevel2, row.unitLevel3, row.unitLevel4]
    .map((v: string) => (v || '').trim())
    .filter(Boolean)
  return parts.length ? parts.join(' / ') : '未登记'
}
</script>

<style scoped>
/* 受影响终端：IP 为主，主机名/短 ID 为辅 */
.endpoint-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  line-height: 1.3;
}
.endpoint-ip {
  font-family: 'JetBrains Mono', 'Consolas', monospace;
  font-size: 13px;
  font-weight: 600;
  color: #0F172A;
}
.endpoint-host {
  font-size: 11px;
  color: #94A3B8;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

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

/* 关键词是最高频入口，给宽一点 */
.filter-kw {
  width: 220px;
}

.elite-date-range {
  max-width: 380px;
}

.elite-date-range :deep(.el-range-editor.el-input__wrapper) {
  background: var(--bg-pale);
  border-radius: 12px;
  box-shadow: none !important;
}

/* 生效条件回显 */
.active-filters {
  display: flex;
  align-items: center;
  flex-wrap: wrap;
  gap: 8px;
  margin-top: 4px;
  padding-top: 14px;
  border-top: 1px dashed var(--card-border);
}

.active-label {
  font-size: 12px;
  color: var(--text-muted);
  font-weight: 600;
}

.active-chip {
  border-radius: 999px !important;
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
  /* 与列上的 show-overflow-tooltip 配合：单行省略，保证每行等高 */
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.event-id-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  /* 必须禁止换行：中文标签 + 英文枚举在窄列里会折成两行，把行高撑成 3 行高，
     列表看着松散且不易扫读。枚举放不下就省略，它只是辅助标识。 */
  flex-wrap: nowrap;
  min-width: 0;
  font-size: 12px;
  color: var(--text-muted);
  font-family: monospace;
  margin-top: 3px;
}

.type-tag {
  flex: 0 0 auto;
  font-family: inherit;
  font-weight: 600;
}

.type-raw {
  flex: 0 1 auto;
  min-width: 0;
  font-size: 11px;
  opacity: .55;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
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

/* ---------- 威胁是什么 + 判定依据 ---------- */
.threat-block {
  background: var(--bg-pale);
  border: 1px solid var(--card-border);
  border-left: 3px solid var(--primary-color, #4f46e5);
  border-radius: 12px;
  padding: 14px 16px;
}

.threat-what {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.65;
}

.basis-list {
  margin: 10px 0 0;
  padding: 0;
  list-style: none;
}

.basis-list li {
  display: flex;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-muted);
  line-height: 1.6;
  margin-bottom: 4px;
}

.basis-dot {
  flex-shrink: 0;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--primary-color, #4f46e5);
  margin-top: 7px;
}

/* ---------- 基线偏差差异表 ---------- */
.diff-summary {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.diff-chip {
  font-size: 12px;
  font-weight: 600;
  padding: 2px 10px;
  border-radius: 999px;
}

.diff-chip.added { background: #FEF2F2; color: #B91C1C; }
.diff-chip.removed { background: #F1F5F9; color: #475569; }
.diff-chip.modified { background: #FFFBEB; color: #B45309; }

.diff-hint {
  font-size: 11.5px;
  color: var(--text-muted);
}

.diff-table {
  background: #fff;
  border-radius: 10px;
  overflow: hidden;
}

:deep(.diff-table .el-table__cell) {
  padding: 5px 0;
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
}

.payload-text {
  margin: 0;
  padding: 12px 14px;
  background: #0F172A;
  color: #E2E8F0;
  border-radius: 10px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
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
