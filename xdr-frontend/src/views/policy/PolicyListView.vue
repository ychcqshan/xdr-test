<!--
  注意：本文件当前**没有被任何路由引用**（router/index.ts 里 /policy 指向 PolicyView.vue）。

  保留它是因为「策略清单」的表格形态已经并入 PolicyView.vue 的下半部分
  （配置表单 + 清单同页），这里是一份独立列表页形态的历史实现。
  改「策略菜单」的行为请改 PolicyView.vue；否则改了这里在界面上看不到任何变化。
-->
<template>
  <div class="animate-slide-up">
    <div class="bento-card page-header-elite mb-10">
      <div class="header-main">
        <div class="title-section">
          <div class="title-with-dot">
            <span class="pulse-dot active"></span>
            <h3>防护策略矩阵</h3>
          </div>
          <p class="subtitle-elite">分层策略体系：全局基准 -> 组织分组 -> 单机定制</p>
        </div>
        <div class="header-actions">
          <el-button type="primary" class="elite-button shadow-btn" @click="handleAdd">
            <el-icon><Plus /></el-icon> 新增策略
          </el-button>
        </div>
      </div>

      <!-- 统一查询条：条件覆盖列表要素（策略名/绑定对象 / 生效层级 / 启用状态） -->
      <FilterBar
        :fields="filterFields"
        v-model="filters"
        @search="onSearch"
        @reset="onReset"
      />
    </div>

    <div class="bento-card table-panel-elite">
      <div class="card-header-elite">
        <div class="header-left">
          <h3>策略清单</h3>
          <span class="count-badge ml-4">共 {{ policies.length }} 条</span>
        </div>
      </div>

      <el-table :data="policies" stripe v-loading="loading">
        <el-table-column prop="name" label="策略名称" min-width="180" />
        <el-table-column label="生效层级" width="120">
          <template #default="{ row }">
            <el-tag :type="getLevelTag(row.scope)" effect="plain" class="elite-tag">
              {{ scopeLabel(row.scope) }}
            </el-tag>
          </template>
        </el-table-column>
        <el-table-column label="绑定对象" min-width="180" show-overflow-tooltip>
          <template #default="{ row }">
            <span v-if="row.scope === 'GLOBAL'" class="bound-global">全网生效</span>
            <span v-else-if="row.targetId" class="bound-target">{{ row.targetId }}</span>
            <span v-else class="bound-empty">未绑定</span>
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
        <el-table-column prop="version" label="版本" width="90">
          <template #default="{ row }">
            <span class="version-badge">v{{ row.version || 1 }}</span>
          </template>
        </el-table-column>
        <el-table-column label="最后修改" width="180">
          <template #default="{ row }">
            <span class="text-muted-sm">{{ formatTime(row.updatedAt) || '-' }}</span>
          </template>
        </el-table-column>
        <el-table-column label="操作" width="200" fixed="right">
          <template #default="{ row }">
            <el-button link type="primary" @click="handleEdit(row)">配置控制项</el-button>
            <el-button link type="danger" @click="handleDelete(row)">删除</el-button>
          </template>
        </el-table-column>
      </el-table>
    </div>

    <!-- 策略编辑对话框 -->
    <el-dialog v-model="dialogVisible" title="安全策略配置" width="600px" class="glass-dialog">
      <el-form :model="form" label-position="top">
        <el-form-item label="策略显示名称">
          <el-input v-model="form.name" placeholder="请输入策略名" />
        </el-form-item>
        <el-form-item label="管控等级">
          <el-select v-model="form.scope" style="width: 100%">
            <el-option label="全局基准" value="GLOBAL" />
            <el-option label="组织分组" value="GROUP" />
            <el-option label="单机定制" value="AGENT" />
          </el-select>
        </el-form-item>
        <el-form-item v-if="form.scope !== 'GLOBAL'" label="绑定对象">
          <el-input
            v-model="form.targetId"
            :placeholder="form.scope === 'GROUP' ? '分组 ID' : '终端 Agent ID'"
          />
        </el-form-item>
        <el-form-item label="启用状态">
          <el-switch
            :model-value="Number(form.status) === 1"
            active-text="启用"
            inactive-text="停用"
            @update:model-value="(v: any) => (form.status = v ? 1 : 0)"
          />
        </el-form-item>
        <el-form-item label="防护设置说明">
          <el-input
            type="textarea"
            v-model="form.content"
            :rows="8"
            placeholder='例如：{"firewall": "on", "usb_allow": ["trust-link"]}'
          />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="dialogVisible = false">取消</el-button>
        <el-button type="primary" @click="submitForm">保存并发布</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, onMounted } from 'vue'
import { getPolicies, savePolicy } from '@/api/policy'
import FilterBar, { type FilterField } from '@/components/common/FilterBar.vue'
import { Plus } from '@element-plus/icons-vue'
import { notify } from '@/components/feedback/toastStore'

const policies = ref<any[]>([])
const loading = ref(false)
const dialogVisible = ref(false)
const form = ref<any>({ name: '', scope: 'GLOBAL', content: '', targetId: '', status: 1 })

const filters = reactive({ keyword: '', scope: '', status: '' })

/** 生效层级：后端列名是 scope，不是 level；这里以 scope 为准 */
function scopeLabel(scope?: string) {
  if (scope === 'GLOBAL') return '全局基准'
  if (scope === 'GROUP') return '组织分组'
  if (scope === 'AGENT') return '单机定制'
  return scope || '未知'
}

/**
 * 查询字段声明。
 *
 * 策略表只有 name / scope / targetId / status 四个可筛字段，
 * 所以条件就是这四者的组合——"列表上展示的列，查询条里都能筛"。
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

onMounted(() => loadData())

/** 点查询：清空条件以外的都不动，只重新取数 */
function onSearch() {
  loadData()
}

function onReset() {
  filters.keyword = ''
  filters.scope = ''
  filters.status = ''
  loadData()
}

async function loadData() {
  loading.value = true
  try {
    // 空串一律不传：空串会被后端当作有效条件去匹配
    const params: Record<string, any> = {}
    for (const [k, v] of Object.entries(filters)) {
      if (typeof v === 'string' && v.trim()) params[k] = v.trim()
    }
    if (params.status !== undefined) params.status = Number(params.status)
    const res: any = await getPolicies(params)
    policies.value = res.data || []
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

function getLevelTag(scope: string) {
  switch (scope) {
    case 'GLOBAL': return 'success'
    case 'GROUP': return 'warning'
    default: return 'primary'
  }
}

function formatTime(val?: string) {
  if (!val) return ''
  return String(val).replace('T', ' ').slice(0, 16)
}

function handleAdd() {
  form.value = { name: '', scope: 'GLOBAL', content: '', targetId: '', status: 1 }
  dialogVisible.value = true
}

function handleEdit(row: any) {
  form.value = { ...row }
  dialogVisible.value = true
}

async function submitForm() {
  if (form.value.scope === 'GLOBAL') form.value.targetId = ''
  /*
    下发是"派发出去等终端来取"，不是"已经生效"。
    离线终端要等它下次上线，所以这里用带补充说明的成功提示，
    不让"已推送"读成"全网点都改好了"。
  */
  const key = notify.progress('正在保存并下发策略…', '终端将在下次拉取周期应用')
  try {
    await savePolicy(form.value)
    notify.settle(key, 'success', '策略已更新并下发', '在线终端会在下个拉取周期生效，离线终端上线后生效')
    dialogVisible.value = false
    loadData()
  } catch (e: any) {
    notify.settle(key, 'error', '策略下发失败', e?.message || undefined)
  }
}

function handleDelete(row: any) {
  // 后端 /api/v1/policies 没有 DELETE 接口（只有 GET/POST 与命令类接口），
  // 原来这里写的是「功能演示：此处将调用物理删除接口」——把开发期占位文案
  // 直接暴露给了监管用户。策略删除的真实影响是"终端侧策略被撤回"，
  // 不该由一句提示假装完成，所以明确告知不可用并说明替代路径。
  // 参数保留：将来接上 DELETE 接口时直接用 row.id，模板不用改。
  void row
  notify.warning('策略删除暂不可用', '如需停用某条策略，请把它编辑为关闭状态后重新下发')
}
</script>

<style scoped>
.page-header-elite { padding: 32px; }
.header-main { display: flex; justify-content: space-between; align-items: flex-start; }
.subtitle-elite { margin: 8px 0 0 0; color: var(--text-muted); font-size: 14px; }

.card-header-elite {
  padding: 16px 32px; display: flex; justify-content: space-between; align-items: center;
}
.header-left { display: flex; align-items: center; }
.card-header-elite h3 { margin: 0; font-size: 15px; font-weight: 800; }
.count-badge {
  font-size: 12px; color: var(--text-muted); font-weight: 700;
  background: var(--bg-pale); padding: 4px 12px; border-radius: 20px;
}

.table-panel-elite :deep(.el-table) { padding: 0 16px 8px; }
.text-muted-sm { font-size: 13px; color: var(--text-muted); }

.bound-global { color: #059669; font-weight: 700; font-size: 13px; }
.bound-target { font-family: var(--font-mono, monospace); font-size: 12.5px; color: var(--text-primary); }
.bound-empty { color: #94A3B8; font-size: 13px; }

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
</style>
