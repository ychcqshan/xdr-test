<template>
  <div class="page-main">
    <!-- Elite Header -->
    <div class="bento-card page-header-elite mb-10">
      <div class="header-main">
        <div class="title-section">
          <div class="title-with-dot">
            <span class="pulse-dot active"></span>
            <h3>防御策略中心</h3>
          </div>
          <p class="subtitle-elite">下发原子级终端安全基座策略，实现勒索防护、合规加固与入侵阻断</p>
        </div>
        <div class="header-actions">
          <div class="sync-status">
            <el-icon><Refresh /></el-icon>
            <span>{{ currentVersion ? `当前版本 v${currentVersion}` : '尚未保存' }}</span>
          </div>
          <el-button type="primary" class="elite-button shadow-btn" :loading="saving" @click="saveAllPolicies">
            <el-icon><Check /></el-icon> 保存并下发
          </el-button>
        </div>
      </div>
    </div>

    <!-- Policy Categories Grid -->
    <el-row :gutter="24">
      <!-- Ransomware Protection -->
      <el-col :span="12" class="mb-10">
        <div class="bento-card policy-card">
          <div class="card-header-elite border-header">
            <div class="header-with-icon">
              <div class="icon-box warning"><el-icon><Lock /></el-icon></div>
              <div class="text">
                <h3>勒索病毒防御 (Anti-Ransomware)</h3>
                <span class="text-muted-xs">监控文件加密行为与诱饵文件触发</span>
              </div>
            </div>
            <el-switch v-model="policyState.ransomware.enabled" />
          </div>
          <div class="policy-body">
            <el-form label-position="top">
              <el-form-item label="诱饵文件路径 (Honeyfiles)">
                <el-input v-model="policyState.ransomware.honeyfilePath" placeholder="C:\Users\Public\Documents\Important.docx" />
              </el-form-item>
              <el-form-item label="加密频率阈值 (文件/秒)">
                <el-slider v-model="policyState.ransomware.threshold" :max="100" show-input />
              </el-form-item>
              <el-form-item label="响应动作">
                <el-checkbox-group v-model="policyState.ransomware.actions">
                  <el-checkbox label="TERM_PROCESS">终止进程</el-checkbox>
                  <el-checkbox label="ISOLATE_HOST">隔离主机</el-checkbox>
                </el-checkbox-group>
              </el-form-item>
            </el-form>
          </div>
        </div>
      </el-col>

      <!-- Peripheral Control -->
      <el-col :span="12" class="mb-10">
        <div class="bento-card policy-card">
          <div class="card-header-elite border-header">
            <div class="header-with-icon">
              <div class="icon-box info"><el-icon><Usb /></el-icon></div>
              <div class="text">
                <h3>外设准入控制 (USB Control)</h3>
                <span class="text-muted-xs">审计并限制外部存储设备的接入</span>
              </div>
            </div>
            <el-switch v-model="policyState.usb.enabled" />
          </div>
          <div class="policy-body">
            <el-form label-position="top">
              <el-form-item label="管控范围">
                <el-checkbox-group v-model="policyState.usb.scope">
                  <el-checkbox label="DISK_DRIVE">移动硬盘</el-checkbox>
                  <el-checkbox label="CD_ROM">光驱/刻录机</el-checkbox>
                  <el-checkbox label="PORTABLE_DEVICE">便携式 MTP 设备</el-checkbox>
                </el-checkbox-group>
              </el-form-item>
              <el-form-item label="准入策略">
                <el-radio-group v-model="policyState.usb.mode">
                  <el-radio label="READ_ONLY">只读模式</el-radio>
                  <el-radio label="BLOCK">完全阻断</el-radio>
                  <el-radio label="AUDIT_ONLY">仅审计</el-radio>
                </el-radio-group>
              </el-form-item>
            </el-form>
          </div>
        </div>
      </el-col>

      <!-- Advanced Command Monitoring -->
      <el-col :span="24">
        <div class="bento-card policy-card">
          <div class="card-header-elite border-header">
            <div class="header-with-icon">
              <div class="icon-box primary"><el-icon><Terminal /></el-icon></div>
              <div class="text">
                <h3>高危指令审计与阻断 (Command EDR)</h3>
                <span class="text-muted-xs">基于 ATT&CK 框架实时拦截可疑命令执行</span>
              </div>
            </div>
            <el-button link type="primary" @click="addRule">新增规则</el-button>
          </div>
          <div class="policy-body">
            <el-table :data="policyState.commands.rules" class="elite-table compact-table">
              <el-table-column prop="name" label="规则名称" width="180" />
              <el-table-column prop="pattern" label="匹配正则 (Regex)" />
              <el-table-column prop="severity" label="严重程度" width="120">
                <template #default="{ row }">
                  <el-tag :type="tagType(row.severity)" size="small">{{ row.severity }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="action" label="拦截响应" width="120" />
              <el-table-column label="操作" width="80" align="center">
                <template #default="{ $index }">
                  <el-button link type="danger" @click="policyState.commands.rules.splice($index, 1)"><el-icon><Delete /></el-icon></el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>
      </el-col>

      <!-- 策略清单：本页上方是"编辑某一条策略"的表单，这里是"库里都有哪些策略"。
           两者并存是因为现场既要改内容，也要看全貌（哪台终端有单机定制、哪条还停用着）。
           查询条与其他列表用同一个组件，条件覆盖本表的全部要素。 -->
      <el-col :span="24">
        <div class="bento-card policy-card mt-10">
          <div class="card-header-elite border-header">
            <div class="header-with-icon">
              <div class="icon-box info"><el-icon><SetUp /></el-icon></div>
              <div class="text">
                <h3>策略清单</h3>
                <span class="text-muted-xs">按生效层级与启用状态查看库中全部策略</span>
              </div>
            </div>
          </div>

          <div class="policy-list-filter">
            <FilterBar
              :fields="filterFields"
              v-model="filters"
              @search="loadList"
              @reset="onListReset"
            />
          </div>

          <div class="policy-body pt-0">
            <el-table :data="policyList" v-loading="listLoading" class="elite-table compact-table">
              <el-table-column prop="name" label="策略名称" min-width="180" show-overflow-tooltip />
              <el-table-column label="生效层级" width="120">
                <template #default="{ row }">
                  <el-tag :type="scopeTag(row.scope)" size="small" effect="plain">{{ scopeLabel(row.scope) }}</el-tag>
                </template>
              </el-table-column>
              <el-table-column label="绑定对象" min-width="180" show-overflow-tooltip>
                <template #default="{ row }">
                  <span v-if="row.scope === 'GLOBAL'" class="bind-global">全网生效</span>
                  <span v-else-if="row.targetId" class="bind-target">{{ row.targetId }}</span>
                  <span v-else class="bind-empty">未绑定</span>
                </template>
              </el-table-column>
              <el-table-column label="启用状态" width="110">
                <template #default="{ row }">
                  <div class="state-pill" :class="Number(row.status) === 1 ? 'on' : 'off'">
                    <span class="state-dot"></span>
                    {{ Number(row.status) === 1 ? '已启用' : '已停用' }}
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="版本" width="90">
                <template #default="{ row }">
                  <span class="version-badge">v{{ row.version || 1 }}</span>
                </template>
              </el-table-column>
              <el-table-column label="最后修改" width="170">
                <template #default="{ row }">
                  <span class="text-muted-sm">{{ fmtTime(row.updatedAt) }}</span>
                </template>
              </el-table-column>
              <el-table-column label="操作" width="110" align="center" fixed="right">
                <template #default="{ row }">
                  <el-button link type="primary" @click="loadIntoForm(row)">载入编辑</el-button>
                </template>
              </el-table-column>
            </el-table>
          </div>
        </div>
      </el-col>
    </el-row>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { 
  Lock, Refresh, Check, Warning, Setting,
  Delete, Plus, SetUp, Search, Connection, Monitor
} from '@element-plus/icons-vue'
import { notify } from '@/components/feedback/toastStore'
import { getPolicies, savePolicy } from '@/api/policy'
import FilterBar, { type FilterField } from '@/components/common/FilterBar.vue'

// Using local icons as fallback or defining them
const Usb = Connection
const Terminal = Monitor

const currentId = ref<string | null>(null)
const currentName = ref('终端安全默认策略')
const currentVersion = ref(0)
const loading = ref(false)
const saving = ref(false)

/* ---------------- 策略清单 ---------------- */

const policyList = ref<any[]>([])
const listLoading = ref(false)
const filters = reactive({ keyword: '', scope: '', status: '' })

/**
 * 清单查询字段。
 *
 * 策略表只有 name / scope / targetId / status 四个可筛字段，
 * 所以条件就是这三者的组合——列表上展示的列，查询条里都能筛。
 * status 用字符串选项、提交时再转数字：el-select 的 value 直接用 0 会被当成空值。
 */
const filterFields: FilterField[] = [
  { key: 'keyword', label: '策略/对象', placeholder: '策略名 或 绑定对象', width: 200 },
  {
    key: 'scope',
    label: '生效层级',
    type: 'select',
    width: 130,
    placeholder: '全部层级',
    options: [
      { label: '全局基准', value: 'GLOBAL' },
      { label: '组织分组', value: 'GROUP' },
      { label: '单机定制', value: 'AGENT' },
    ],
    display: (v: any) => scopeLabel(String(v)),
  },
  {
    key: 'status',
    label: '启用状态',
    type: 'select',
    width: 120,
    placeholder: '全部',
    options: [
      { label: '已启用', value: '1' },
      { label: '已停用', value: '0' },
    ],
    display: (v: any) => (String(v) === '1' ? '已启用' : '已停用'),
  },
]

/** 生效层级中文名：后端列名是 scope，不是 level */
function scopeLabel(scope?: string) {
  if (scope === 'GLOBAL') return '全局基准'
  if (scope === 'GROUP') return '组织分组'
  if (scope === 'AGENT') return '单机定制'
  return scope || '未知'
}

function scopeTag(scope?: string) {
  if (scope === 'GLOBAL') return 'success'
  if (scope === 'GROUP') return 'warning'
  return 'primary'
}

function fmtTime(val?: string) {
  if (!val) return '-'
  return String(val).replace('T', ' ').slice(0, 16)
}

async function loadList() {
  listLoading.value = true
  try {
    // 空串一律不传：空串会被后端当作有效条件去匹配
    const params: Record<string, any> = {}
    for (const [k, v] of Object.entries(filters)) {
      if (typeof v === 'string' && v.trim()) params[k] = v.trim()
    }
    if (params.status !== undefined) params.status = Number(params.status)
    const res: any = await getPolicies(params)
    policyList.value = res.data || []
  } catch {
    /* 拦截器已提示 */
  } finally {
    listLoading.value = false
  }
}

function onListReset() {
  filters.keyword = ''
  filters.scope = ''
  filters.status = ''
  loadList()
}

/** 把某条清单行载入上方表单，避免用户手抄 id */
function loadIntoForm(row: any) {
  currentId.value = row.id
  currentName.value = row.name || '终端安全默认策略'
  currentVersion.value = row.version || 0
  applyContent(row.content)
  notify.success(`已载入「${row.name}」`, '修改后点右上角保存并下发')
}

const policyState = reactive({
  ransomware: {
    enabled: true,
    honeyfilePath: 'C:\\Users\\Public\\Security\\Honeyfile.dat',
    threshold: 15,
    actions: ['TERM_PROCESS']
  },
  usb: {
    enabled: false,
    scope: ['DISK_DRIVE', 'CD_ROM'],
    mode: 'READ_ONLY'
  },
  alert: {
    minLevel: 'MEDIUM'
  },
  commands: {
    rules: [
      { name: 'PsExec 探测', pattern: 'psexec', severity: 'HIGH', action: 'ALERT' },
      { name: 'Mimikatz 执行', pattern: 'mimikatz|sekurlsa', severity: 'CRITICAL', action: 'BLOCK' },
      { name: '编码 PowerShell', pattern: 'powershell.*-enc', severity: 'MEDIUM', action: 'ALERT' }
    ]
  }
})

/** 从服务端加载全局策略，没有则保留默认值待首次保存 */
async function loadPolicy() {
  loading.value = true
  try {
    const res: any = await getPolicies()
    const list: any[] = res.data || []
    const target = list
      .filter(p => p.scope === 'GLOBAL')
      .sort((a, b) => (b.version || 0) - (a.version || 0))[0] || list[0]

    if (!target) return

    currentId.value = target.id
    currentName.value = target.name || '终端安全默认策略'
    currentVersion.value = target.version || 0
    applyContent(target.content)
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

function applyContent(content?: string) {
  if (!content) return
  try {
    const c = JSON.parse(content)
    if (c.ransomware) Object.assign(policyState.ransomware, c.ransomware)
    if (c.usb) Object.assign(policyState.usb, c.usb)
    if (c.alert) Object.assign(policyState.alert, c.alert)
    if (c.commands?.rules) policyState.commands.rules = c.commands.rules
  } catch {
    notify.warning('策略内容解析失败', '已回退到默认值')
  }
}

/** 保存到服务端。Agent 在下一个策略拉取周期才会生效 */
async function saveAllPolicies() {
  saving.value = true
  try {
    await savePolicy({
      id: currentId.value || undefined,
      name: currentName.value,
      scope: 'GLOBAL',
      targetId: null,
      content: JSON.stringify(policyState),
      status: 1
    })
    notify.success('策略已保存', 'Agent 将在下个拉取周期应用')
    await loadPolicy()
    // 清单同步刷新：否则刚存完还显示旧版本号，看起来像"没保存成功"
    await loadList()
  } catch {
    /* 拦截器已提示 */
  } finally {
    saving.value = false
  }
}

function addRule() {
  policyState.commands.rules.push({
    name: '新建规则',
    pattern: '.*',
    severity: 'LOW',
    action: 'ALERT'
  })
}

function tagType(s: string) {
  if (s === 'CRITICAL') return 'danger'
  if (s === 'HIGH') return 'warning'
  return 'info'
}

onMounted(() => {
  loadPolicy()
  loadList()
})
</script>

<style scoped>
.page-header-elite { padding: 32px; }
.header-main { display: flex; justify-content: space-between; align-items: center; gap: 24px; flex-wrap: wrap; }
.header-actions { display: flex; align-items: center; gap: 20px; flex-shrink: 0; }
.sync-status { display: flex; align-items: center; gap: 8px; font-size: 12px; color: var(--text-muted); font-weight: 600; white-space: nowrap; }

.header-with-icon { display: flex; align-items: center; gap: 16px; }
.icon-box {
  width: 48px; height: 48px; border-radius: 12px;
  display: flex; align-items: center; justify-content: center;
  font-size: 24px;
}
.icon-box.warning { background: #FEF2F2; color: #EF4444; }
.icon-box.info { background: #F0F9FF; color: #0EA5E9; }
.icon-box.primary { background: #EEF2FF; color: #4F46E5; }

.policy-card { padding: 0; }
.border-header { padding: 20px 32px; border-bottom: 1px solid var(--card-border); display: flex; justify-content: space-between; align-items: center; }
.policy-body { padding: 24px 32px; }
.policy-body.pt-0 { padding-top: 8px; }

/* 策略清单的查询条：左右留白与卡片内容对齐 */
.policy-list-filter { padding: 0 32px 4px; }

.mt-10 { margin-top: 24px; }

.bind-global { color: #059669; font-weight: 700; font-size: 13px; }
.bind-target { font-family: var(--font-mono, monospace); font-size: 12.5px; color: var(--text-primary); }
.bind-empty { color: #94A3B8; font-size: 13px; }

.version-badge {
  display: inline-block; padding: 2px 8px; background: #F1F5F9; border-radius: 6px;
  font-size: 11px; font-weight: 800; color: #64748B; border: 1px solid #E2E8F0;
}

.state-pill {
  display: inline-flex; align-items: center; gap: 8px; padding: 4px 12px;
  border-radius: 20px; font-size: 11px; font-weight: 700;
}
.state-pill .state-dot { width: 6px; height: 6px; border-radius: 50%; }
.state-pill.on { background: #ECFDF5; color: #059669; }
.state-pill.on .state-dot { background: #10B981; box-shadow: 0 0 8px #10B981; }
.state-pill.off { background: #F1F5F9; color: #64748B; }
.state-pill.off .state-dot { background: #94A3B8; }

.text-muted-xs { font-size: 11px; color: var(--text-muted); display: block; margin-top: 2px; }
.text-muted-sm { font-size: 13px; color: var(--text-muted); }

:deep(.el-form-item__label) { font-weight: 700; color: var(--text-primary); font-size: 13px; margin-bottom: 8px !important; }
:deep(.el-slider) { margin-left: 10px; margin-right: 15px; }
</style>
