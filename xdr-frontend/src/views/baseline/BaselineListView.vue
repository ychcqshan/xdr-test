<template>
  <div class="page-main">
    <!-- Elite Header -->
    <div class="bento-card page-header-elite mb-10">
      <div class="header-main">
        <div class="title-section">
          <div class="title-with-dot">
            <span class="pulse-dot active"></span>
            <h3>基线标准管理</h3>
          </div>
          <p class="subtitle-elite">实时核对端点配置，追踪系统配置漂移与基线偏差</p>
        </div>
        <div class="header-actions">
          <el-button type="primary" plain class="elite-button" :loading="batchLoading" @click="handleBatchLearning">
            <el-icon><Compass /></el-icon> 基线全网学习
          </el-button>
          <el-button type="primary" class="elite-button shadow-btn" @click="handleCreate">
            <el-icon><Plus /></el-icon> 定义新基线
          </el-button>
        </div>
      </div>
    </div>

    <!-- 真实统计（跟随选中终端） -->
    <div class="stat-row mb-10">
      <div class="bento-card stat-card">
        <span class="stat-label">生效基线</span>
        <span class="stat-value">{{ stats.activeBaselines }}</span>
        <span class="stat-sub">{{ selectedAgentLabel }}</span>
      </div>
      <div class="bento-card stat-card">
        <span class="stat-label">近 7 天偏差总数</span>
        <span class="stat-value" :class="{ danger: stats.recentViolations > 0 }">{{ stats.recentViolations }}</span>
        <span class="stat-sub">按比对记录累计</span>
      </div>
      <div class="bento-card stat-card">
        <span class="stat-label">最近偏差</span>
        <span class="stat-value-sm">{{ latestSummary }}</span>
        <span class="stat-sub">{{ latestTime }}</span>
      </div>
    </div>

    <!-- Tabs Container -->
    <div class="elite-tabs-container mb-10">
      <el-tabs v-model="activeType" class="elite-tabs no-border-tabs" @tab-change="handleTypeChange">
        <el-tab-pane v-for="tab in tabs" :key="tab.name" :label="tab.label" :name="tab.name" />
      </el-tabs>
    </div>

    <!-- Main Table Card -->
    <div class="bento-card table-panel-elite">
      <div class="card-header-elite border-header">
        <div class="header-left">
          <h3>基线快照列表</h3>
          <span class="count-badge ml-4">活跃基线: {{ baselines.length }}</span>
        </div>
        <!-- 统一查询条：条件覆盖列表要素（终端 / 单位 / 责任人 / 状态 / 快照时间） -->
        <div class="header-filters">
          <FilterBar
            :fields="filterFields"
            v-model="filters"
            v-model:timeValue="timeFilters"
            @search="onSearch"
            @reset="onReset"
          />
        </div>
      </div>

      <div class="table-wrapper-elite">
        <el-table :data="baselines" v-loading="loading" class="elite-table no-border-table"
                  highlight-current-row @row-click="handleRowClick">
          <el-table-column prop="agentId" label="关联 Agent ID" width="200">
            <template #default="{ row }">
              <span class="text-primary-bold">{{ row.agentId?.substring(0, 16) }}</span>
            </template>
          </el-table-column>

          <!-- 单位要素：显示完整四级路径。基线表里 unit_level1..4 恒为 NULL，
               值由服务端按终端归属解析后回填，所以这里只有一级等于没有信息。 -->
          <el-table-column label="所属单位" min-width="180" show-overflow-tooltip>
            <template #default="{ row }">
              <span>{{ unitPath(row) }}</span>
            </template>
          </el-table-column>
          <el-table-column prop="responsiblePerson" label="责任人" width="100" />

          <el-table-column prop="version" label="基线版本" width="120">
            <template #default="{ row }">
              <div class="version-badge">v{{ row.version }}</div>
            </template>
          </el-table-column>

          <el-table-column prop="status" label="合规状态" width="140">
            <template #default="{ row }">
              <div class="elite-status-pill" :class="row.status.toLowerCase()">
                <span class="status-dot"></span>
                {{ statusLabel(row.status) }}
                <span v-if="row.status === 'LEARNING' && row.sampleRounds" class="ml-4">
                  已采 {{ row.sampleRounds }} 轮
                </span>
              </div>
            </template>
          </el-table-column>

          <el-table-column prop="updatedAt" label="最后快照时间" min-width="180">
            <template #default="{ row }">
              <span class="text-muted-sm">{{ formatTime(row.updatedAt) || '-' }}</span>
            </template>
          </el-table-column>

          <el-table-column label="交互操作" width="180" fixed="right">
            <template #default="{ row }">
              <div class="table-ops">
                <el-button link type="primary" class="op-btn" @click.stop="viewDiff(row)">
                  <el-icon><Connection /></el-icon> 漂移分析
                </el-button>
                <el-divider direction="vertical" />
                <el-dropdown trigger="click" @click.stop>
                  <el-button link class="op-btn">管理</el-button>
                  <template #dropdown>
                    <el-dropdown-menu class="elite-dropdown-menu">
                      <el-dropdown-item @click="viewItems(row)">查看明细</el-dropdown-item>
                      <el-dropdown-item @click="handleCopy(row)">克隆副本</el-dropdown-item>
                      <el-dropdown-item @click="handlePromote(row)">设为全网模板</el-dropdown-item>
                      <el-dropdown-item
                        v-if="row.status === 'LEARNING'"
                        divided
                        :disabled="completing === row.agentId"
                        @click="handleCompleteLearning(row)"
                      >立即完成学习</el-dropdown-item>
                      <el-dropdown-item divided @click="handleApprove(row)">固化为基线</el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </template>
          </el-table-column>
        </el-table>

        <div class="pagination-footer">
          <el-pagination
            v-model:current-page="page"
            v-model:page-size="pageSize"
            :total="total"
            :page-sizes="[10, 20, 50]"
            layout="total, prev, pager, next, sizes"
            @change="fetchBaselines"
          />
        </div>
      </div>
    </div>

    <!-- Diff Dialog (Elite) -->
    <el-dialog v-model="diffVisible" title="基线轨迹追踪分析" width="1080px" class="elite-dialog custom-large-dialog">
      <div class="elite-diff-layout">
        <div class="diff-pane">
          <div class="pane-header">
            <span class="dot standard"></span>
            <h4>基线内核标准（{{ currentBaselineItems.length }} 项）</h4>
          </div>
          <div class="pane-content standard">
            <div v-if="!currentBaselineItems.length" class="empty-tip">该基线暂无条目</div>
            <pre v-else>{{ formatItems(currentBaselineItems) }}</pre>
          </div>
        </div>

        <div class="diff-visual-divider">
          <div class="arrow-line"></div>
          <el-icon size="24" color="var(--primary-color)"><Switch /></el-icon>
          <div class="arrow-line"></div>
        </div>

        <div class="diff-pane">
          <div class="pane-header">
            <span class="dot drift"></span>
            <h4>最近一次比对</h4>
          </div>
          <div class="pane-content realtime">
            <div v-if="!latestDiff" class="empty-tip">
              Agent 尚未上报快照比对结果</div>
            <template v-else>
              <div class="diff-summary">
                <span class="chip added">新增 {{ latestDiff.addedCount || 0 }}</span>
                <span class="chip removed">缺失 {{ latestDiff.removedCount || 0 }}</span>
                <span class="chip modified">修改 {{ latestDiff.modifiedCount || 0 }}</span>
              </div>
              <div class="diff-time">{{ formatTime(latestDiff.collectedAt) }}</div>

              <div class="diff-group" v-for="group in diffGroups" :key="group.key">
                <h5 :class="group.key">{{ group.label }}（{{ group.items.length }}）</h5>
                <ul>
                  <li v-for="(item, idx) in group.items" :key="idx">{{ describeItem(group.key, item) }}</li>
                </ul>
              </div>
            </template>
          </div>
        </div>
      </div>
      <template #footer>
        <div class="dialog-footer">
          <el-button @click="diffVisible = false" class="elite-button tertiary">关闭</el-button>
          <el-button type="primary" class="elite-button shadow-btn" @click="handleApprove(diffRow)">
            更新基线标准
          </el-button>
        </div>
      </template>
    </el-dialog>

    <!-- 明细只读对话框 -->
    <el-dialog v-model="itemsVisible" title="基线明细" width="720px" class="elite-dialog">
      <div class="pane-content standard items-dialog-body">
        <div v-if="!itemRows.length" class="empty-tip">暂无明细</div>
        <pre v-else>{{ formatItems(itemRows) }}</pre>
      </div>
      <template #footer>
        <el-button class="elite-button tertiary" @click="itemsVisible = false">关闭</el-button>
      </template>
    </el-dialog>

    <!-- 定义新基线：选终端 + 定采样时长 -->
    <el-dialog v-model="createVisible" title="定义新基线" width="560px" class="elite-dialog">
      <div class="create-baseline-body">
        <p class="create-tip">
          对选中的终端发起{{ typeLabel(activeType) }}基线学习。学习期内探针每上报一轮快照，
          系统就把这一轮的内容累计一次；到期或点「立即完成学习」时，出现率 ≥50% 的项写进基线。
        </p>

        <el-form label-width="90px">
          <el-form-item label="目标终端">
            <el-select
              v-model="createForm.agentId"
              filterable
              placeholder="选择终端（可搜索主机名）"
              style="width: 100%"
            >
              <el-option
                v-for="t in terminals"
                :key="t.agentId"
                :label="terminalLabel(t)"
                :value="t.agentId"
              />
            </el-select>
            <div class="form-hint">共 {{ terminals.length }} 台终端可选，离线终端会在下次在线时开始上报</div>
          </el-form-item>

          <el-form-item label="采样时长">
            <el-radio-group v-model="createForm.durationHours">
              <el-radio-button :value="1">1 小时</el-radio-button>
              <el-radio-button :value="6">6 小时</el-radio-button>
              <el-radio-button :value="24">24 小时</el-radio-button>
            </el-radio-group>
            <div class="form-hint">时长只决定自动成稿的时间点，期间可随时手动完成</div>
          </el-form-item>
        </el-form>
      </div>
      <template #footer>
        <el-button class="elite-button tertiary" @click="createVisible = false">取消</el-button>
        <el-button type="primary" class="elite-button shadow-btn" :loading="creating" @click="submitCreate">
          开始学习
        </el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import {
  getBaselines, getBaselineItems, approveBaseline, startLearning, completeLearning,
  getBaselineStats, getBaselineDiffs, copyBaseline, promoteToTemplate
} from '@/api/baseline'
import { getAssets } from '@/api/asset'
import FilterBar, { type FilterField } from '@/components/common/FilterBar.vue'
import { Plus, Compass, Connection, Switch } from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { notify } from '@/components/feedback/toastStore'

const activeType = ref('PROCESS')
const tabs = [
  { label: '运行进程', name: 'PROCESS' },
  { label: '监听端口', name: 'PORT' },
  { label: '账号登录', name: 'LOGIN' },
  { label: '外设授权', name: 'USB' },
  { label: '已装软件', name: 'SOFTWARE' },
]

const filters = reactive({
  agentId: '',
  unit: '',
  responsiblePerson: '',
  status: '',
})

/** 时间范围单独持有：FilterBar 用 timeValue 承载日期区间，与文本条件分开 */
const timeFilters = ref<Record<string, [string, string] | null>>({ learningEnd: null })

/**
 * 查询字段声明：条件覆盖列表上展示的要素（终端 / 单位 / 责任人 / 状态 / 快照时间）。
 *
 * 「所属单位」用跨级模糊而不是精确下拉：基线的单位不在自己表里
 * （baseline.unit_level1..4 全项目无一处写入），是从资产库解析出来回填的，
 * 做成精确下拉需要先聚合去重；而运维通常只记得"华北"这种片段，本来也不知道它在第几级。
 */
const filterFields: FilterField[] = [
  { key: 'agentId', label: '终端', placeholder: '终端 ID 或尾号', width: 190 },
  { key: 'unit', label: '所属单位', placeholder: '任一级单位名称', width: 160 },
  { key: 'responsiblePerson', label: '责任人', placeholder: '姓名查找', width: 120 },
  {
    key: 'status',
    label: '合规状态',
    type: 'select',
    width: 130,
    placeholder: '全部状态',
    options: [
      { label: '学习中', value: 'LEARNING' },
      { label: '待审核', value: 'PENDING_REVIEW' },
      { label: '已固化', value: 'ACTIVE' },
      { label: '已停用', value: 'INACTIVE' },
    ],
    display: (v: any) => statusLabel(String(v)),
  },
  { key: 'learningEnd', label: '快照时间', type: 'datetimerange' },
]

const baselines = ref<any[]>([])
const loading = ref(false)
const page = ref(1)
const pageSize = ref(20)
const total = ref(0)
const batchLoading = ref(false)
const selectedRow = ref<any>(null)

/**
 * 终端清单：来自资产服务，不是来自"已有基线"。
 * 基线学习的目标是「还没有基线的机器」，从基线列表里取终端等于要求先有基线才能建基线。
 */
const terminals = ref<any[]>([])

const createVisible = ref(false)
const creating = ref(false)
const createForm = reactive({ agentId: '', durationHours: 24 })
const completing = ref('')

const stats = reactive<any>({ activeBaselines: 0, recentViolations: 0, details: {}, latest: {} })

const diffVisible = ref(false)
const diffRow = ref<any>(null)
const currentBaselineItems = ref<any[]>([])
const latestDiff = ref<any>(null)

const itemsVisible = ref(false)
const itemRows = ref<any[]>([])

const selectedAgentLabel = computed(() =>
  selectedRow.value ? `终端 ${String(selectedRow.value.agentId).slice(-8)}` : '未选择终端')

const latestSummary = computed(() => {
  const latest = stats.latest || {}
  const types = Object.keys(latest)
  const type = types[0]
  if (!type) return '无偏差记录'
  const item: any = latest[type]
  return `${typeLabel(type)} 偏差 ${item.totalDiff}`
})

const latestTime = computed(() => {
  const latest = stats.latest || {}
  const types = Object.keys(latest)
  const type = types[0]
  return type ? formatTime(latest[type].collectedAt) : ''
})

/** 后端时间为 ISO 串（T 分隔），直接渲染会带 T 且撑出卡片宽度 */
function formatTime(val?: string) {
  if (!val) return ''
  return String(val).replace('T', ' ').slice(0, 16)
}

/**
 * 单位路径：把回填的四级单位拼成一条可读路径。
 * 空值、'-' 都跳过（历史数据里用 '-' 表示"未分配"），
 * 一级都没有时显式写「未分配单位」而不是留白，留白会让人以为列渲染坏了。
 */
function unitPath(b: any) {
  const parts = [b?.unitLevel1, b?.unitLevel2, b?.unitLevel3, b?.unitLevel4].filter(
    (x: any) => x && String(x).trim() && String(x).trim() !== '-'
  )
  return parts.length ? parts.join(' / ') : '未分配单位'
}

const diffGroups = computed(() => {
  const detail = parseDetail(latestDiff.value?.detail)
  return [
    { key: 'added', label: '新增', items: detail.added || [] },
    { key: 'removed', label: '缺失', items: detail.removed || [] },
    { key: 'modified', label: '修改', items: detail.modified || [] },
  ].filter(g => g.items.length > 0)
})

onMounted(() => {
  fetchBaselines()
  fetchTerminals()
})

/** 拉全量终端作为学习目标来源。在线排前面：离线终端要等它下次上线才开始上报 */
async function fetchTerminals() {
  try {
    const res: any = await getAssets({ page: 1, size: 200 })
    const data = res.data
    const list = Array.isArray(data) ? data : (data?.records || [])
    terminals.value = list.slice().sort((a: any, b: any) => {
      const rank = (t: any) => (t.status === 'ONLINE' ? 0 : 1)
      return rank(a) - rank(b) || String(a.hostname || '').localeCompare(String(b.hostname || ''))
    })
  } catch {
    terminals.value = []
  }
}

function terminalLabel(t: any) {
  const name = t.hostname || String(t.agentId).slice(-8)
  const state = t.status === 'ONLINE' ? '在线' : '离线'
  return `${name} · ${t.osType || ''} · ${state}`
}

function statusLabel(status: string) {
  const map: Record<string, string> = {
    ACTIVE: '已固化', LEARNING: '学习中', PENDING_REVIEW: '待审核', INACTIVE: '已停用'
  }
  return map[status] || status
}

function typeLabel(type: string) {
  const map: Record<string, string> = {
    PROCESS: '进程', PORT: '端口', LOGIN: '登录', USB: '外设', SOFTWARE: '软件'
  }
  return map[type] || type
}

/** 点查询：回第一页，否则在第 N 页筛选后可能落到空页 */
function onSearch() {
  page.value = 1
  fetchBaselines()
}

/** 重置：清空全部条件（含时间范围）后再查，避免残留旧条件 */
function onReset() {
  filters.agentId = ''
  filters.unit = ''
  filters.responsiblePerson = ''
  filters.status = ''
  timeFilters.value = { learningEnd: null }
  page.value = 1
  fetchBaselines()
}

async function fetchBaselines() {
  loading.value = true
  try {
    // 空串一律不传：空串会被后端当作有效条件去匹配，导致"什么都没填却筛出 0 条"
    const params: Record<string, any> = {
      type: activeType.value,
      page: page.value,
      size: pageSize.value,
    }
    for (const [k, v] of Object.entries(filters)) {
      if (typeof v === 'string' && v.trim()) params[k] = v.trim()
    }
    const range = timeFilters.value.learningEnd
    if (range && range.length === 2) {
      params.startTime = range[0]
      params.endTime = range[1]
    }

    const res: any = await getBaselines(params)
    // 后端 page>0 返回分页对象，page=0 返回数组，这里两种都兼容
    const data = res.data
    const list = Array.isArray(data) ? data : (data?.records || [])
    baselines.value = list
    total.value = Array.isArray(data) ? data.length : (data?.total || list.length)

    selectedRow.value = list[0] || null
    if (selectedRow.value) {
      await fetchStats(selectedRow.value.agentId)
    } else {
      resetStats()
    }
  } finally {
    loading.value = false
  }
}

function resetStats() {
  stats.activeBaselines = 0
  stats.recentViolations = 0
  stats.details = {}
  stats.latest = {}
}

async function fetchStats(agentId: string) {
  try {
    const res: any = await getBaselineStats(agentId)
    const data = res.data || {}
    stats.activeBaselines = data.activeBaselines || 0
    stats.recentViolations = data.recentViolations || 0
    stats.details = data.details || {}
    stats.latest = data.latest || {}
  } catch {
    resetStats()
  }
}

/** 切换类型时重置选中与统计，避免沿用上一个类型的残值 */
async function handleTypeChange() {
  selectedRow.value = null
  resetStats()
  await fetchBaselines()
}

async function handleRowClick(row: any) {
  selectedRow.value = row
  await fetchStats(row.agentId)
}

async function viewDiff(row: any) {
  diffRow.value = row
  try {
    const [itemsRes, diffsRes]: any[] = await Promise.all([
      getBaselineItems(row.id),
      getBaselineDiffs(row.agentId, row.type, 1),
    ])
    currentBaselineItems.value = itemsRes.data || []
    const diffs = diffsRes.data || []
    latestDiff.value = diffs.length ? diffs[0] : null
    diffVisible.value = true
  } catch {
    // 拦截器已提示
  }
}

async function viewItems(row: any) {
  try {
    const res: any = await getBaselineItems(row.id)
    itemRows.value = res.data || []
    itemsVisible.value = true
  } catch {
    // 拦截器已提示
  }
}

/**
 * 全网学习：对「还没有基线」的终端批量发起学习。
 *
 * 目标来源是资产清单里的终端，不是当前列表里的基线行 —— 否则第一台机器永远无法开始。
 * 已有该类型基线的（任何状态）跳过，避免重复触发报"正在学习中"。
 */
async function handleBatchLearning() {
  await fetchTerminals()

  // 用全量列表判断"哪些终端已有该类型基线"，不能用当前页（分页 20 条会漏判，导致重复发起）
  let existing = new Set<string>()
  try {
    const res: any = await getBaselines({ type: activeType.value })
    const all = Array.isArray(res.data) ? res.data : (res.data?.records || [])
    existing = new Set(all.map((b: any) => b.agentId))
  } catch {
    existing = new Set(baselines.value.map(b => b.agentId))
  }

  const targets = terminals.value
    .map(t => t.agentId)
    .filter((id: string) => id && !existing.has(id))

  if (!targets.length) {
    notify.warning(
      terminals.value.length
        ? `全部 ${terminals.value.length} 台终端都已有${typeLabel(activeType.value)}基线，无需学习`
        : '还没有终端上报，先确认探针已安装并在线'
    )
    return
  }

  batchLoading.value = true
  let ok = 0
  let fail = 0
  // 逐台下发是串行网络请求，50 台要十几秒 —— 用 progress 占位，别让点完就静默
  const key = notify.progress('正在下发基线学习指令…', `目标 ${Math.min(targets.length, 50)} 台终端`)
  for (const agentId of targets.slice(0, 50)) {
    try {
      await startLearning(agentId, activeType.value, 24)
      ok++
    } catch {
      fail++
    }
  }
  batchLoading.value = false
  // 有失败就用 warning 色：这不是全成功，不能拿绿色勾盖过去
  notify.settle(
    key,
    fail ? 'warning' : 'success',
    `已对 ${ok} 台终端发起学习（24 小时采样）${fail ? `，${fail} 台失败` : ''}`
  )
  await fetchBaselines()
}

/** 定义新基线：先选终端再定采样时长，不再手输 Agent ID */
function handleCreate() {
  createForm.agentId = ''
  createForm.durationHours = 24
  createVisible.value = true
}

async function submitCreate() {
  if (!createForm.agentId) {
    notify.warning('请选择要建立基线的终端')
    return
  }
  creating.value = true
  try {
    await startLearning(createForm.agentId, activeType.value, createForm.durationHours)
    notify.success(
      `已启动${typeLabel(activeType.value)}基线学习，采样 ${createForm.durationHours} 小时`,
      '期间探针每轮上报都会被计入，到期自动成稿'
    )
    createVisible.value = false
    await fetchBaselines()
  } catch {
    /* 拦截器已提示 */
  } finally {
    creating.value = false
  }
}

/** 立即完结学习：不再等定时任务，直接把已采到的样本成稿 */
async function handleCompleteLearning(row: any) {
  if (!row?.agentId) return
  completing.value = row.agentId
  try {
    await ElMessageBox.confirm(
      `立即结束「${String(row.agentId).slice(-8)}」的${typeLabel(row.type)}基线学习并成稿？` +
      '采样不足会明确告知原因。',
      '完成学习',
      { confirmButtonText: '立即成稿', cancelButtonText: '取消', type: 'warning', customClass: 'elite-message-box' }
    )
    const res: any = await completeLearning(row.agentId, row.type)
    const d = res.data || {}
    if (d.finished) {
      notify.success(
        `成稿 ${d.kept} 条，状态：${statusLabel(d.status)}`,
        `采样 ${d.rounds} 轮、共 ${d.sampled} 项`
      )
      await fetchBaselines()
    } else {
      // 未成稿不是"操作错了"，是采样不够 —— 具体原因必须给出来，否则用户只会反复重试
      notify.warning('未成稿', `原因：${d.reason || '采样不足'}`)
    }
  } catch (e: any) {
    if (e !== 'cancel' && e !== 'close') { /* 拦截器已提示 */ }
  } finally {
    completing.value = ''
  }
}

async function handleCopy(row: any) {
  try {
    const result: any = await ElMessageBox.prompt(
      `将 ${row.type} 基线克隆到目标 Agent，输入目标 Agent ID`,
      '克隆基线',
      { confirmButtonText: '克隆', cancelButtonText: '取消', inputPlaceholder: 'AGENT-XXXXXXXX' }
    )
    const value = result?.value
    if (!value) return
    await copyBaseline(row.agentId, String(value).trim(), row.type)
    notify.success('基线已克隆', '目标终端需审核后生效')
    await fetchBaselines()
  } catch (e: any) {
    if (e !== 'cancel' && e !== 'close') { /* 拦截器已提示 */ }
  }
}

/**
 * 设为全网模板：把一台终端的生效基线变成"所有终端都该长这样"的标准。
 * 之后没建本地基线的终端会自动按模板比对，并在首次上报时落地本地记录，
 * 这样不需要一台台去点"开始学习"再等 7 天审批。
 */
async function handlePromote(row: any) {
  if (!row) return
  if (row.status !== 'ACTIVE') {
    notify.warning('只有已固化（ACTIVE）的基线才能设为模板', '请先固化为基线')
    return
  }
  try {
    await ElMessageBox.confirm(
      `将 ${typeLabel(row.type)} 基线（来自 ${row.agentId}）设为全网模板？` +
      '之后所有尚未建立本地基线的终端都会按它比对，并在首次上报时自动建档。',
      '设为全网模板',
      { confirmButtonText: '设为模板', cancelButtonText: '取消', type: 'warning', customClass: 'elite-message-box' }
    )
    await promoteToTemplate(row.id || row.baselineId)
    notify.success('已设为全网模板', '终端下次上报时自动按模板建档')
    await fetchBaselines()
  } catch (e: any) {
    if (e !== 'cancel' && e !== 'close') { /* 拦截器已提示 */ }
  }
}

async function handleApprove(row: any) {
  if (!row) return
  try {
    await ElMessageBox.confirm(
      `确定将终端 ${String(row.agentId).slice(-8)} 的 ${typeLabel(row.type)} 基线固化为生效标准吗？`,
      '操作确认',
      { confirmButtonText: '立即固化', cancelButtonText: '取消', type: 'warning', customClass: 'elite-message-box' }
    )
    await approveBaseline(row.agentId, row.type)
    notify.success('基线已固化')
    diffVisible.value = false
    await fetchBaselines()
  } catch (e: any) {
    if (e !== 'cancel' && e !== 'close') { /* 拦截器已提示 */ }
  }
}

function parseDetail(detail: any) {
  if (!detail) return {}
  if (typeof detail === 'object') return detail
  try {
    return JSON.parse(detail)
  } catch {
    return {}
  }
}

function describeItem(kind: string, item: any): string {
  if (!item) return '-'
  if (kind === 'modified') {
    const before = item.baseline || {}
    const after = item.current || {}
    return `${describeItem('added', before)} → ${describeItem('added', after)}`
  }
  switch (activeType.value) {
    case 'PROCESS':
      return `${item.name || ''} ${item.path ? '(' + item.path + ')' : ''}`.trim()
    case 'PORT':
      return `${item.protocol || ''}/${item.port || ''} ${item.processName || ''}`.trim()
    case 'USB':
      return item.serialNumber || item.name || JSON.stringify(item)
    case 'LOGIN':
      return `${item.username || ''} ${item.loginType || ''}`.trim()
    case 'SOFTWARE':
      return `${item.name || ''} ${item.version ? 'v' + item.version : ''}`.trim()
    default:
      return JSON.stringify(item)
  }
}

function formatItems(items: any[]) {
  return items.map(i => i.itemKey || JSON.stringify(i)).join('\n')
}
</script>

<style scoped>
.pagination-footer {
  display: flex;
  justify-content: flex-end;
  padding: 16px 20px 4px;
}
.page-header-elite { padding: 32px; }
.header-main { display: flex; justify-content: space-between; align-items: flex-start; }
.subtitle-elite { margin: 8px 0 0 0; color: var(--text-muted); font-size: 14px; }

.stat-row { display: grid; grid-template-columns: repeat(3, minmax(0, 1fr)); gap: 16px; }
.stat-card { padding: 20px 24px; display: flex; flex-direction: column; gap: 6px; }
.stat-label { font-size: 12px; font-weight: 700; color: var(--text-muted); letter-spacing: 0.04em; }
.stat-value { font-size: 28px; font-weight: 800; color: var(--text-primary); line-height: 1.1; }
.stat-value.danger { color: #F43F5E; }
.stat-value-sm {
  font-size: 16px;
  font-weight: 700;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}
.stat-sub {
  font-size: 12px;
  color: var(--text-muted);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.elite-tabs-container { padding: 0 32px; }
.border-header {
  padding: 16px 32px; border-bottom: 1px solid var(--card-border);
  display: flex; justify-content: space-between; align-items: center;
}
.header-left { display: flex; align-items: center; }
.mini-search-form { display: flex; align-items: center; }
.mini-search-form :deep(.el-form-item) { margin-bottom: 0 !important; margin-right: 16px !important; }
.mini-search-form :deep(.el-form-item__label) { font-size: 12px; font-weight: 700; color: var(--text-muted); }
.mini-search-form :deep(.el-input__inner) { height: 32px; font-size: 12px; }

.count-badge {
  font-size: 12px; color: var(--text-muted); font-weight: 700;
  background: var(--bg-pale); padding: 4px 12px; border-radius: 20px;
}

.table-wrapper-elite { padding: 8px 16px; }
.text-primary-bold { font-weight: 700; color: var(--text-primary); }
.text-muted-sm { font-size: 13px; color: var(--text-muted); }

.version-badge {
  display: inline-block; padding: 2px 8px; background: #F1F5F9; border-radius: 6px;
  font-size: 11px; font-weight: 800; color: #64748B; border: 1px solid #E2E8F0;
}

.elite-status-pill {
  display: inline-flex; align-items: center; gap: 8px; padding: 4px 12px;
  border-radius: 20px; font-size: 11px; font-weight: 700;
  text-transform: uppercase; letter-spacing: 0.05em;
}
.elite-status-pill .status-dot { width: 6px; height: 6px; border-radius: 50%; }
.elite-status-pill.active { background: #ECFDF5; color: #059669; }
.elite-status-pill.active .status-dot { background: #10B981; box-shadow: 0 0 8px #10B981; }
.elite-status-pill.learning { background: #EEF2FF; color: #4F46E5; }
.elite-status-pill.learning .status-dot { background: #6366F1; }
.elite-status-pill.pending_review { background: #FFFBEB; color: #B45309; }
.elite-status-pill.pending_review .status-dot { background: #F59E0B; }
.elite-status-pill.inactive { background: #F1F5F9; color: #64748B; }
.elite-status-pill.inactive .status-dot { background: #94A3B8; }

.table-ops { display: flex; align-items: center; }
.op-btn { font-weight: 700; font-size: 13px; }

.elite-diff-layout { display: flex; height: 540px; gap: 20px; padding: 10px 0; }
.diff-pane {
  flex: 1; display: flex; flex-direction: column; background: var(--bg-pale);
  border-radius: 20px; padding: 24px; border: 1px solid var(--card-border);
}
.pane-header { display: flex; align-items: center; gap: 12px; margin-bottom: 20px; }
.pane-header h4 { margin: 0; font-size: 14px; font-weight: 800; color: var(--text-primary); }
.pane-header .dot { width: 8px; height: 8px; border-radius: 50%; }
.pane-header .dot.standard { background: #10B981; }
.pane-header .dot.drift { background: #F43F5E; }

.pane-content {
  flex: 1; background: white; border-radius: 12px; padding: 16px;
  overflow-y: auto; font-family: 'JetBrains Mono', monospace; font-size: 13px;
  border: 1px solid var(--card-border);
}
.pane-content.standard { color: #059669; }
.pane-content.realtime { color: #334155; border-color: rgba(244, 63, 94, 0.2); }
.items-dialog-body { height: 60vh; }

.empty-tip { color: var(--text-muted); font-size: 13px; padding: 24px 0; text-align: center; }

.diff-summary { display: flex; gap: 10px; margin-bottom: 8px; }
.chip {
  padding: 3px 10px; border-radius: 12px; font-size: 12px; font-weight: 700;
  font-family: var(--font-sans, inherit);
}
.chip.added { background: #FEF2F2; color: #DC2626; }
.chip.removed { background: #F1F5F9; color: #475569; }
.chip.modified { background: #FFFBEB; color: #B45309; }
.diff-time { font-size: 12px; color: var(--text-muted); margin-bottom: 14px; }

.diff-group { margin-bottom: 14px; }
.diff-group h5 {
  margin: 0 0 6px 0; font-size: 12px; font-weight: 800; letter-spacing: 0.04em;
}
.diff-group h5.added { color: #DC2626; }
.diff-group h5.removed { color: #64748B; }
.diff-group h5.modified { color: #B45309; }
.diff-group ul { margin: 0; padding-left: 18px; }
.diff-group li { font-size: 12px; line-height: 1.8; color: #334155; word-break: break-all; }

.diff-visual-divider {
  display: flex; flex-direction: column; align-items: center; justify-content: center; gap: 10px;
}
.arrow-line { width: 1px; height: 60px; background: linear-gradient(to bottom, transparent, var(--card-border), transparent); }

/* 定义新基线对话框 */
.create-baseline-body { padding: 4px 4px 0; }
.create-tip {
  font-size: 12.5px; line-height: 1.8; color: #5B6675;
  background: var(--bg-subtle, #F5F8FD); border-radius: 8px;
  padding: 12px 14px; margin: 0 0 18px;
}
.form-hint { font-size: 11.5px; color: #8A94A6; line-height: 1.6; margin-top: 6px; }
</style>
