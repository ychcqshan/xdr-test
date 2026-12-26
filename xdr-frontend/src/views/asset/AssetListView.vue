<template>
  <div class="page-main">
    <!-- Page Header & Search (Elite Glass Card) -->
    <header class="page-header bento-card search-section entrance-stagger" style="--delay: 0.1s">
      <div class="header-content">
        <div class="title-group">
          <h1>资产全量库</h1>
          <p class="subtitle">所有受控端点与云端资产的实时清单看板</p>
        </div>
        
        <!-- 统一查询条：字段声明式传入，布局/回显/重置由组件收口 -->
        <FilterBar
          :fields="filterFields"
          v-model="filters"
          @search="onSearch"
          @reset="onReset"
        />
      </div>
    </header>

    <!-- Asset Table (Elite Bento Container) -->
    <div class="table-container bento-card entrance-stagger" style="--delay: 0.2s">
      <div class="table-header">
        <div class="header-left">
          <div class="indicator-dot"></div>
          <h3>资产清单列表</h3>
        </div>
        <div class="header-right">
          <span class="count-badge">当前共计 {{ total }} 台受控资产</span>
          <el-radio-group v-model="viewMode" size="small" class="view-switch">
            <el-radio-button value="card">卡片</el-radio-button>
            <el-radio-button value="table">列表</el-radio-button>
          </el-radio-group>
          <el-button
            size="small"
            :disabled="!selectedIds.length"
            @click="handleExportSelected"
          >
            导出选中 {{ selectedIds.length ? `(${selectedIds.length})` : '' }}
          </el-button>
          <el-button size="small" type="primary" :loading="exporting" @click="handleExportAll">
            导出台账
          </el-button>
        </div>
      </div>
      
      <el-table 
        v-if="viewMode === 'table'"
        :data="assets" 
        v-loading="loading" 
        row-key="id"
        @row-click="showDetail"
        @selection-change="onSelectionChange"
        class="elite-table"
      >
        <el-table-column type="selection" width="46" />
        <el-table-column prop="hostname" label="受控端点名称" min-width="140">
          <template #default="{ row }">
            <el-popover
              placement="right"
              :width="320"
              trigger="hover"
              popper-class="elite-popover"
            >
              <template #reference>
                <div class="host-cell clickable">
                  <div class="os-icon" :class="row.osType.toLowerCase()">
                    <el-icon><Platform /></el-icon>
                  </div>
                  <div class="host-info">
                    <span class="hostname">{{ row.hostname }}</span>
                  </div>
                </div>
              </template>
              <div class="popover-content">
                <div class="popover-header">
                  <span class="popover-title">端点详细信息</span>
                </div>
                <ul class="popover-list">
                  <li><strong>Agent ID:</strong> {{ row.agentId }}</li>
                  <li><strong>OS 版本:</strong> {{ row.osVersion }}</li>
                  <li><strong>内网地址:</strong> {{ row.ipAddress }}</li>
                  <li><strong>物理地址:</strong> {{ row.macAddress }}</li>
                </ul>
              </div>
            </el-popover>
          </template>
        </el-table-column>
        
        <!-- 单位要素：显示完整四级路径而不是只显示一级。
             只显示"央企集团"无法区分它属于哪个分公司，运维还得点进详情才知道。 -->
        <el-table-column label="所属单位" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span>{{ unitPath(row) }}</span>
          </template>
        </el-table-column>
        <el-table-column prop="responsiblePerson" label="责任人" width="100" />
        
        <el-table-column prop="ipAddress" label="局域网地址" width="160">
          <template #default="{ row }">
            <span class="ip-text">{{ row.ipAddress }}</span>
          </template>
        </el-table-column>

        <el-table-column prop="status" label="实时状态" width="120">
          <template #default="{ row }">
            <div class="status-pill" :class="row.status.toLowerCase()">
              <span class="status-dot" :class="row.status.toLowerCase()"></span>
              <span>{{ row.status === 'ONLINE' ? '在线' : '离线' }}</span>
            </div>
          </template>
        </el-table-column>

        <el-table-column prop="riskScore" label="安全评分" width="180">
          <template #default="{ row }">
            <div class="risk-meter">
              <el-progress
                :percentage="row.riskScore || 0"
                :stroke-width="8"
                :show-text="false"
                :color="getRiskColor(row.riskScore)"
              />
              <span class="risk-value" :style="{ color: getRiskColor(row.riskScore) }">
                {{ row.riskScore || 0 }}%
              </span>
            </div>
          </template>
        </el-table-column>

        <el-table-column prop="lastHeartbeat" label="最后在线心跳" width="180">
          <template #default="{ row }">
            <span class="time-text">{{ formatTime(row.lastHeartbeat) }}</span>
          </template>
        </el-table-column>
      </el-table>

      <!-- 卡片式资产台账 -->
      <div v-else class="ledger-grid" v-loading="loading">
        <div
          v-for="a in assets"
          :key="a.id"
          class="ledger-card"
          @click="showDetail(a)"
        >
          <div class="ledger-top">
            <div class="os-chip" :class="(a.osType || '').toLowerCase()">
              {{ osLabel(a.osType) }}
            </div>
            <div class="ledger-status">
              <span class="status-dot" :class="(a.status || '').toLowerCase()"></span>
              <span :class="(a.status || '').toLowerCase()">{{ a.status === 'ONLINE' ? '在线' : '离线' }}</span>
            </div>
          </div>

          <h4 class="ledger-host" :title="a.hostname">{{ a.hostname || '未知主机' }}</h4>
          <div class="ledger-ip">{{ a.ipAddress || '--' }}</div>

          <div class="ledger-owner">
            <span class="owner-unit">{{ unitPath(a) }}</span>
            <span class="owner-name">{{ a.responsiblePerson || '未指定责任人' }}</span>
          </div>

          <div class="ledger-specs">
            <div class="spec"><em>{{ memGb(a.memoryTotal) }}</em><span>内存</span></div>
            <div class="spec"><em>{{ diskGb(a.diskTotal) }}</em><span>磁盘</span></div>
            <div class="spec"><em>{{ a.cpuArch || '--' }}</em><span>架构</span></div>
          </div>

          <div class="ledger-risk">
            <div class="risk-label">
              <span>安全评分</span>
              <strong :style="{ color: getRiskColor(a.riskScore) }">{{ a.riskScore ?? 0 }}</strong>
            </div>
            <el-progress
              :percentage="a.riskScore || 0"
              :stroke-width="6"
              :show-text="false"
              :color="getRiskColor(a.riskScore)"
            />
          </div>

          <div class="ledger-foot">
            <span>{{ formatTime(a.lastHeartbeat) }}</span>
            <span class="go-detail">查看画像 →</span>
          </div>
        </div>

        <el-empty v-if="!loading && !assets.length" description="没有符合条件的资产" style="grid-column: 1/-1" />
      </div>

      <div class="pagination-footer">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          :total="total"
          :page-sizes="[15, 30, 50]"
          layout="prev, pager, next, sizes"
          @change="loadData"
        />
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { useRouter } from 'vue-router'
import dayjs from 'dayjs'
import { getAssets, exportAssets } from '@/api/asset'
import { Platform, Search } from '@element-plus/icons-vue'
import { notify } from '@/components/feedback/toastStore'
// 统一查询条：各列表共用同一套布局与交互，避免"每个列表查询体验都不一样"
import FilterBar, { type FilterField } from '@/components/common/FilterBar.vue'

const router = useRouter()
const assets = ref<any[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(15)
const loading = ref(false)
// 台账默认用卡片视图，批量操作在两种视图下都可用
const viewMode = ref<'card' | 'table'>('card')
const selectedIds = ref<string[]>([])
const exporting = ref(false)
const filters = reactive({ 
  keyword: '', 
  osType: '', 
  status: '',
  unit: '',
  ipAddress: '',
  responsiblePerson: ''
})

/**
 * 查询字段声明。
 *
 * 改造前这里是 5 个手写 el-form-item，宽度、间距、回车行为各页不一；
 * 现在只需声明"要哪些字段"，布局与回显由 FilterBar 统一。
 * 新增 unit（跨级模糊）与 ipAddress：运维通常只记得"华北"或某个网段，
 * 不记得它精确落在第几级单位。
 */
const filterFields: FilterField[] = [
  { key: 'keyword', label: '资产身份', placeholder: '主机名 / IP / Agent ID', width: 220 },
  {
    key: 'osType', label: '操作系统', type: 'select', width: 140,
    placeholder: '全部平台',
    options: [
      { label: 'Windows', value: 'WINDOWS' },
      { label: 'Linux', value: 'LINUX' },
      { label: '麒麟 (Kylin)', value: 'KYLIN' },
      { label: '统信 (UOS)', value: 'UOS' },
    ],
  },
  {
    key: 'status', label: '在线状态', type: 'select', width: 110,
    placeholder: '全部',
    options: [
      { label: '在线', value: 'ONLINE' },
      { label: '离线', value: 'OFFLINE' },
    ],
  },
  { key: 'unit', label: '所属单位', placeholder: '任一级单位名称', width: 160 },
  { key: 'ipAddress', label: 'IP 地址', placeholder: 'IP 或网段', width: 140 },
  { key: 'responsiblePerson', label: '责任人', placeholder: '姓名查找', width: 120 },
]

onMounted(() => loadData())

/** 点查询：回第一页，否则在第 5 页筛选后可能落到空页 */
function onSearch() {
  page.value = 1
  loadData()
}

/** 重置：清空全部条件后再查，避免残留旧条件 */
function onReset() {
  filters.keyword = ''
  filters.osType = ''
  filters.status = ''
  filters.unit = ''
  filters.ipAddress = ''
  filters.responsiblePerson = ''
  page.value = 1
  loadData()
}

async function loadData() {
  loading.value = true
  try {
    // 空串一律不传：空串会被后端当作有效条件去匹配，导致"什么都没填却筛出 0 条"
    const params: Record<string, any> = { page: page.value, size: pageSize.value }
    for (const [k, v] of Object.entries(filters)) {
      if (typeof v === 'string' && v.trim()) params[k] = v.trim()
    }
    const res = await getAssets(params)
    assets.value = res.data?.records || []
    total.value = res.data?.total || 0
  } catch { /* error handled by interceptor */ } finally {
    loading.value = false
  }
}

function showDetail(row: any) {
  router.push({
    name: 'AssetDetail',
    params: { id: row.id },
    query: { agentId: row.agentId }
  })
}

/**
 * 单位完整路径。
 *
 * asset 表只有 unit_level1/2 两列（三四级在 asset_user），所以这里最多拼到二级；
 * 再退化到 department。空层级跳过，避免出现"央企集团 / / "这种残缺路径。
 */
function unitPath(a: any) {
  const parts = [a?.unitLevel1, a?.unitLevel2, a?.department].filter(
    (x: any) => x && String(x).trim() && String(x).trim() !== '-'
  )
  return parts.length ? parts.join(' / ') : '未分配单位'
}

/**
 * riskScore 后端存的是健康分（100 - 告警/基线扣分），越高越好。
 * 原先 >70 显示红色是反的，会把健康终端标成高危。
 */
function getRiskColor(score: number) {
  const s = score ?? 100
  if (s >= 80) return '#10B981'
  if (s >= 60) return '#F59E0B'
  return '#EF4444'
}

/**
 * 后端返回的是 ISO 串（2026-12-04T17:41:49），没有空格，
 * 原先 split(' ')[1] 取不到值会原样输出整串，卡片上就成了未格式化的时间。
 */
function formatTime(time: string) {
  if (!time) return '--'
  const d = dayjs(time)
  return d.isValid() ? d.format('MM-DD HH:mm') : time
}

function osLabel(os: string) {
  const map: Record<string, string> = {
    WINDOWS: 'Windows', LINUX: 'Linux', KYLIN: '麒麟', UOS: '统信'
  }
  return map[(os || '').toUpperCase()] || os || 'Unknown'
}

function memGb(bytes: number) {
  if (!bytes) return '--'
  return (bytes / 1024 / 1024 / 1024).toFixed(0) + 'G'
}

function diskGb(bytes: number) {
  if (!bytes) return '--'
  return (bytes / 1024 / 1024 / 1024).toFixed(0) + 'G'
}

function onSelectionChange(rows: any[]) {
  selectedIds.value = rows.map(r => r.id)
}

/**
 * 导出 CSV。后端异常时返回的是 JSON 而不是文件流，
 * 这里必须先判 content-type，否则会把一段错误信息存成 .csv
 */
async function downloadCsv(params: Record<string, any>, fileName: string) {
  exporting.value = true
  /*
    导出是耗时工作：5000 条要等几秒。所以用 progress 形态占住那个位置，
    在**同一张卡**上变成结果 —— 而不是点完按钮什么都不说、几秒后才冒出一句"已导出"。
    离开这个页面时卡还在，用户能看见它到底成没成。
  */
  const key = notify.progress('正在导出资产台账…', '导出完成后可直接在浏览器下载列表中取用')
  try {
    const res: any = await exportAssets(params)
    const contentType = res.headers?.['content-type'] || ''

    if (contentType.includes('application/json')) {
      const text = await (res.data as Blob).text()
      const err = JSON.parse(text || '{}')
      // 服务端明确拒绝（权限/参数）：这不是"网络抖动"，把原话给人看
      notify.settle(key, 'error', err.message || '导出失败')
      return
    }

    const blob = new Blob([res.data], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = fileName
    document.body.appendChild(link)
    link.click()
    link.remove()
    URL.revokeObjectURL(url)
    notify.settle(key, 'success', '台账已导出', fileName)
  } catch (e: any) {
    // 拦截器已弹过网络层错误，这里只把这张 progress 卡收尾，不再叠第二个提示
    notify.settle(key, 'error', '导出失败', e?.message || '网络异常')
  } finally {
    exporting.value = false
  }
}

function handleExportAll() {
  const stamp = new Date().toISOString().slice(0, 10)
  downloadCsv({ ...filters, limit: 5000 }, `资产台账-${stamp}.csv`)
}

function handleExportSelected() {
  if (!selectedIds.value.length) {
    notify.warning('请先勾选需要导出的资产')
    return
  }
  downloadCsv({ ids: selectedIds.value.join(',') }, `资产台账-选中${selectedIds.value.length}台.csv`)
}
</script>

<style scoped>
.page-header {
  margin-bottom: 40px; /* Standardize to mb-10 */
  padding: var(--space-xl);
}

.title-group h1 {
  font-size: 28px;
  margin: 0;
  color: var(--text-primary);
}

.subtitle {
  color: var(--text-muted);
  font-size: 14px;
  margin-top: 4px;
}

.elite-search-form {
  margin-top: 24px;
  display: flex;
  align-items: flex-end;
  gap: 16px;
  flex-wrap: wrap;
}

:deep(.el-form-item) {
  margin-bottom: 0 !important;
  margin-right: 0 !important;
}

:deep(.el-form-item__label) {
  font-size: 13px;
  font-weight: 700;
  color: var(--text-secondary);
  margin-bottom: 6px !important;
  line-height: 1.2 !important;
  display: flex !important;
  align-items: center !important;
}

:deep(.el-input__wrapper), :deep(.el-select .el-input__wrapper) {
  background-color: #F1F5F9 !important;
  box-shadow: none !important;
  border-radius: 12px !important;
  border: 1px solid transparent !important;
  transition: all 0.2s;
}

:deep(.el-input__wrapper.is-focus) {
  background-color: white !important;
  border-color: var(--primary-color) !important;
  box-shadow: 0 0 0 4px var(--primary-glow) !important;
}

.table-container {
  padding: 0; /* Remove padding to let table bleed horizontally but we use bento-card */
}

/* Ensure bento-card in list view has internal padding for header but table overflows nicely */
.table-header {
  padding: var(--space-lg) var(--space-xl);
  display: flex;
  justify-content: space-between;
  align-items: center;
  border-bottom: 1px solid var(--card-border);
}

.header-left {
  display: flex;
  align-items: center;
  gap: 12px;
}

.indicator-dot {
  width: 12px;
  height: 12px;
  background: var(--primary-color);
  border-radius: 4px;
  box-shadow: 0 0 10px var(--primary-glow);
}

h3 {
  margin: 0;
  font-size: 18px;
}

.count-badge {
  font-size: 12px;
  font-weight: 600;
  color: var(--primary-color);
  background: var(--primary-glow);
  padding: 6px 14px;
  border-radius: 12px;
}

.elite-table {
  padding: 0 var(--space-xl);
}

.host-cell {
  display: flex;
  align-items: center;
  gap: 12px;
}

.os-icon {
  width: 36px;
  height: 36px;
  background: #F8FAFC;
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--text-muted);
}

.os-icon.windows { color: #00A4EF; }
.os-icon.linux { color: #FCC624; }

.host-info {
  display: flex;
  flex-direction: column;
}

.hostname {
  font-weight: 800;
  color: var(--text-primary);
  font-size: 15px;
  line-height: 1.2;
}

.agent-id {
  font-size: 11px;
  color: var(--text-light);
  font-family: monospace;
}

.ip-text, .time-text {
  font-weight: 500;
  color: var(--text-secondary);
  font-size: 13px;
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 12px;
  border-radius: 20px;
  font-size: 12px;
  font-weight: 600;
}

.status-pill.online {
  background: #ECFDF5;
  color: #065F46;
}

.status-pill.offline {
  background: #F1F5F9;
  color: #64748B;
}

.risk-meter {
  display: flex;
  align-items: center;
  gap: 12px;
}

:deep(.el-progress) {
  flex: 1;
}

.risk-value {
  font-weight: 800;
  font-size: 13px;
  width: 40px;
}

.pagination-footer {
  padding: var(--space-lg) var(--space-xl);
  display: flex;
  justify-content: flex-end;
  border-top: 1px solid var(--card-border);
}

/* ---------- 卡片式资产台账 ---------- */
.header-right {
  display: flex;
  align-items: center;
  gap: 10px;
  flex-wrap: wrap;
}

.view-switch :deep(.el-radio-button__inner) {
  border: none;
  border-radius: 8px !important;
  background: #F1F5F9;
  font-weight: 600;
  padding: 6px 14px;
}

.view-switch :deep(.el-radio-button.is-active .el-radio-button__inner) {
  background: var(--primary-color);
  color: #fff;
  box-shadow: none;
}

.ledger-grid {
  display: grid;
  grid-template-columns: repeat(auto-fill, minmax(272px, 1fr));
  gap: 18px;
  padding: 22px var(--space-xl) 10px;
  min-height: 220px;
}

.ledger-card {
  background: #FFFFFF;
  border: 1px solid #EEF2F7;
  border-radius: 16px;
  padding: 18px;
  cursor: pointer;
  transition: transform 0.22s ease, box-shadow 0.22s ease, border-color 0.22s ease;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.04);
}

.ledger-card:hover {
  transform: translateY(-3px);
  border-color: var(--primary-color);
  box-shadow: 0 12px 28px rgba(79, 70, 229, 0.12);
}

.ledger-top {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.os-chip {
  font-size: 11px;
  font-weight: 700;
  padding: 3px 10px;
  border-radius: 999px;
  background: #EEF2FF;
  color: #4F46E5;
  letter-spacing: 0.3px;
}

.os-chip.linux { background: #ECFDF5; color: #059669; }
.os-chip.kylin { background: #FEF2F2; color: #DC2626; }
.os-chip.uos { background: #FFF7ED; color: #EA580C; }

.ledger-status {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  font-weight: 600;
  color: #94A3B8;
}

.ledger-status .status-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #CBD5E1;
}

.ledger-status .status-dot.online { background: #10B981; box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.15); }
.ledger-status .status-dot.offline { background: #CBD5E1; }
.ledger-status .online { color: #10B981; }
.ledger-status .offline { color: #94A3B8; }

.ledger-host {
  font-size: 17px;
  font-weight: 700;
  color: #0F172A;
  margin: 14px 0 4px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ledger-ip {
  font-family: 'JetBrains Mono', 'Consolas', monospace;
  font-size: 13px;
  font-weight: 600;
  color: #4F46E5;
}

.ledger-owner {
  display: flex;
  flex-direction: column;
  gap: 2px;
  margin: 12px 0;
}

.owner-unit { font-size: 12px; font-weight: 600; color: #334155; }
.owner-name { font-size: 12px; color: #94A3B8; }

.ledger-specs {
  display: grid;
  grid-template-columns: repeat(3, 1fr);
  gap: 8px;
  padding: 10px 0;
  border-top: 1px dashed #EEF2F7;
  border-bottom: 1px dashed #EEF2F7;
}

.spec { display: flex; flex-direction: column; align-items: center; gap: 2px; }
.spec em { font-style: normal; font-size: 13px; font-weight: 700; color: #0F172A; }
.spec span { font-size: 11px; color: #94A3B8; }

.ledger-risk { margin-top: 12px; }

.risk-label {
  display: flex;
  justify-content: space-between;
  font-size: 12px;
  color: #64748B;
  margin-bottom: 5px;
}

.risk-label strong { font-size: 13px; }

.ledger-foot {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-top: 12px;
  font-size: 11px;
  color: #94A3B8;
}

.go-detail {
  color: var(--primary-color);
  font-weight: 600;
  opacity: 0;
  transition: opacity 0.2s;
}

.ledger-card:hover .go-detail { opacity: 1; }
</style>
