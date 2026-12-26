<template>
  <div class="page-main">
    <!-- 统一查询条：条件覆盖列表要素（账号/姓名/部门 / 角色 / 状态 / 单位） -->
    <div class="bento-card filter-panel-elite mb-10">
      <FilterBar
        :fields="filterFields"
        v-model="searchQuery"
        @search="handleFilter"
        @reset="handleReset"
      />
    </div>

    <el-row :gutter="32" class="elite-row">
      <!-- 组织架构树 (Elite Sidebar) -->
      <el-col :span="6">
        <div class="bento-card tree-panel-elite">
          <div class="card-header-elite compact">
            <div class="title-with-dot">
              <span class="pulse-dot"></span>
              <h3>组织架构</h3>
            </div>
            <el-button link type="primary" @click="addOrg" class="header-action-btn">
              <el-icon><Plus /></el-icon>
            </el-button>
          </div>
          
          <el-tree
            :data="orgData"
            :props="defaultProps"
            highlight-current
            default-expand-all
            class="elite-tree"
            :expand-on-click-node="false"
          >
            <template #default="{ node, data }">
              <span class="elite-tree-node">
                <span class="node-label text-truncate" :title="node.label">
                  <el-icon class="folder-icon"><FolderOpened v-if="node.expanded" /><Folder v-else /></el-icon>
                  {{ node.label }}
                </span>
                <span class="node-actions-fade">
                  <el-button link @click.stop="handleEditOrg(data)" class="action-icon">
                    <el-icon><EditPen /></el-icon>
                  </el-button>
                  <el-button link type="danger" @click.stop="deleteOrg(data)" class="action-icon delete">
                    <el-icon><Delete /></el-icon>
                  </el-button>
                </span>
              </span>
            </template>
          </el-tree>
        </div>
      </el-col>

      <!-- 用户列表 (Main Bento Content) -->
      <el-col :span="18">
        <div class="bento-card table-panel-elite">
          <div class="card-header-elite border-header">
            <h3>活跃账户列表</h3>
            <el-button type="primary" class="elite-button shadow-btn" @click="addUser">
              <el-icon><Plus /></el-icon> 新增账户
            </el-button>
          </div>
          
          <div class="table-wrapper">
            <el-table :data="filteredUsers" v-loading="loading" stripe border class="elite-table compact-table">
              <el-table-column prop="username" label="账户名" width="140">
                <template #default="{ row }">
                  <div class="user-cell">
                    <el-avatar :size="24" class="mr-2">{{ row.username.charAt(0).toUpperCase() }}</el-avatar>
                    <span class="text-primary-bold">{{ row.username }}</span>
                  </div>
                </template>
              </el-table-column>
              <el-table-column prop="realName" label="真实姓名" width="100" />
              <el-table-column prop="role" label="角色级别" width="130">
                <template #default="{ row }">
                  <el-tag :type="getRoleType(row.role)" size="small" effect="light" class="elite-tag">
                    {{ row.role }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="department" label="所属部门" min-width="130" show-overflow-tooltip>
                <template #default="{ row }">
                  <span class="text-muted-sm">{{ row.department }}</span>
                </template>
              </el-table-column>
              <!-- 单位要素：账户本身登记了四级单位，只显示部门会让人分不清是哪个分公司的人 -->
              <el-table-column label="所属单位" min-width="180" show-overflow-tooltip>
                <template #default="{ row }">
                  <span class="text-muted-sm">{{ row.unitPath }}</span>
                </template>
              </el-table-column>
              <el-table-column prop="lastLogin" label="最后活跃" width="160" />
              <el-table-column label="服务状态" width="100" align="center">
                <template #default="{ row }">
                  <el-switch 
                    v-model="row.active" 
                    inline-prompt
                    active-text="启用"
                    inactive-text="禁用"
                    @change="toggleUser(row)"
                  />
                </template>
              </el-table-column>
              <el-table-column label="管理操作" width="120" align="center">
                <template #default="{ row }">
                  <div class="action-icons">
                    <el-tooltip content="修改信息" placement="top">
                      <el-button circle size="small" @click="editUser(row)">
                        <el-icon><Edit /></el-icon>
                      </el-button>
                    </el-tooltip>
                    <el-tooltip content="删除账户" placement="top">
                      <el-button circle size="small" type="danger" plain @click="confirmDelete(row)">
                        <el-icon><Delete /></el-icon>
                      </el-button>
                    </el-tooltip>
                  </div>
                </template>
              </el-table-column>
            </el-table>
          </div>

          <div class="pagination-container">
            <el-pagination
              layout="total, prev, pager, next"
              :total="users.length"
              :page-size="10"
              class="elite-pagination"
            />
          </div>
        </div>
      </el-col>
    </el-row>

    <!-- Org Edit Dialog -->
    <el-dialog
      v-model="orgDialogVisible"
      title="修改部门名称"
      width="400px"
      class="elite-dialog"
    >
      <el-form :model="editOrgForm">
        <el-form-item label="部门名称">
          <el-input v-model="editOrgForm.label" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="orgDialogVisible = false">取消</el-button>
        <el-button type="primary" @click="saveOrg">保存修改</el-button>
      </template>
    </el-dialog>

    <!-- 账户信息编辑：只改资料，不含登录名与口令（口令需单独的改密流程） -->
    <el-dialog v-model="userDialogVisible" title="修改账户信息" width="560px" class="elite-dialog">
      <el-form :model="editUserForm" label-width="88px">
        <el-form-item label="账户名">
          <el-input :model-value="editUserForm.username" disabled />
          <div class="form-hint">登录名不可修改：历史记录里的操作人以登录名保存，改了会对不上。</div>
        </el-form-item>
        <el-form-item label="真实姓名">
          <el-input v-model="editUserForm.realName" placeholder="选填" />
        </el-form-item>
        <el-form-item label="角色">
          <el-select v-model="editUserForm.roleCode" placeholder="选择角色" style="width: 100%">
            <el-option label="超级管理员" value="ADMIN" />
            <el-option label="审计员" value="AUDITOR" />
            <el-option label="运维人员" value="OPERATOR" />
          </el-select>
        </el-form-item>
        <el-form-item label="所属部门">
          <el-input v-model="editUserForm.department" placeholder="选填" />
        </el-form-item>
        <el-form-item label="岗位">
          <el-input v-model="editUserForm.post" placeholder="选填" />
        </el-form-item>
        <el-form-item label="一级单位">
          <el-input v-model="editUserForm.unitLevel1" placeholder="如：某集团公司" />
        </el-form-item>
        <el-form-item label="二级单位">
          <el-input v-model="editUserForm.unitLevel2" placeholder="选填" />
        </el-form-item>
        <el-form-item label="三级单位">
          <el-input v-model="editUserForm.unitLevel3" placeholder="选填" />
        </el-form-item>
        <el-form-item label="四级单位">
          <el-input v-model="editUserForm.unitLevel4" placeholder="选填" />
        </el-form-item>
        <el-form-item label="电话">
          <el-input v-model="editUserForm.phone" placeholder="选填" />
        </el-form-item>
        <el-form-item label="邮箱">
          <el-input v-model="editUserForm.email" placeholder="选填" />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="userDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="userSaving" @click="saveUser">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted } from 'vue'
import {
  Share, Plus, User, Search, Folder, FolderOpened,
  EditPen, Delete, MoreFilled, Filter, Edit
} from '@element-plus/icons-vue'
import { ElMessageBox } from 'element-plus'
import { notify } from '@/components/feedback/toastStore'
import { getUsers, updateUser, updateUserStatus, deleteUser } from '@/api/auth'
import FilterBar, { type FilterField } from '@/components/common/FilterBar.vue'

const searchQuery = reactive({ keyword: '', role: '', unit: '', status: '' })
const orgDialogVisible = ref(false)
const editOrgForm = ref({ label: '', id: '' })

const userDialogVisible = ref(false)
const userSaving = ref(false)
const editUserForm = ref({
  id: '',
  username: '',
  realName: '',
  roleCode: '',
  department: '',
  post: '',
  phone: '',
  email: '',
  unitLevel1: '',
  unitLevel2: '',
  unitLevel3: '',
  unitLevel4: ''
})

/**
 * 组织架构树 —— **目前是本地占位数据，不对应任何后端接口**。
 *
 * 之前这里的「新增/改名/删除部门」三个按钮都会弹成功提示，
 * 但只改了前端数组，刷新页面就复原（改名/删除是"假成功"，
 * 新增更直接弹"功能开发中"）。
 *
 * 现在改成：树照常展示（它确实反映了产品的单位层级命名习惯），
 * 但把写操作明确标为不可用——**宁可让按钮变灰，也不要在界面上演戏**。
 * 需要真正可维护时再引入 organization 表与接口，届时把下面三个函数
 * 换成真实调用即可，模板不用动。
 */
const orgEditable = false

const orgData = ref([
  {
    id: '1',
    label: '集团总部',
    children: [
      { id: '2', label: '研发中心', children: [{ id: '4', label: '后端组' }, { id: '5', label: '前端组' }] },
      { id: '3', label: '运维部' },
      { id: '6', label: '安全审计部' },
    ],
  },
])

const defaultProps = { children: 'children', label: 'label' }

const loading = ref(false)
const users = ref<any[]>([])

/** 后端 UserInfo 与页面字段命名不同，在这里统一映射，模板不用改 */
const ROLE_LABEL: Record<string, string> = {
  ADMIN: '超级管理员',
  AUDITOR: '审计员',
  OPERATOR: '运维人员'
}

/**
 * 查询字段声明。
 *
 * role 的 value 用后端枚举（ADMIN/AUDITOR/OPERATOR），不是中文标签：
 * 原来下拉传的是「超级管理员」这类中文，而后端存的是枚举，
 * 所以那个筛选即使在本地也是永远筛不出东西的。
 */
const filterFields: FilterField[] = [
  { key: 'keyword', label: '账号/姓名', placeholder: '账号、姓名 或 部门', width: 200 },
  {
    key: 'role',
    label: '角色',
    type: 'select',
    width: 130,
    placeholder: '全部角色',
    options: [
      { label: '超级管理员', value: 'ADMIN' },
      { label: '审计员', value: 'AUDITOR' },
      { label: '运维人员', value: 'OPERATOR' },
    ],
    display: (v: any) => ROLE_LABEL[String(v)] || String(v),
  },
  {
    key: 'status',
    label: '服务状态',
    type: 'select',
    width: 120,
    placeholder: '全部',
    options: [
      { label: '启用', value: '1' },
      { label: '禁用', value: '0' },
    ],
    display: (v: any) => (String(v) === '1' ? '启用' : '禁用'),
  },
  { key: 'unit', label: '所属单位', placeholder: '任一级单位名称', width: 160 },
]

/** 单位路径：四级单位拼成可读路径，全空时显式写「未登记」 */
function unitPathOf(u: any) {
  const parts = [u.unitLevel1, u.unitLevel2, u.unitLevel3, u.unitLevel4].filter(
    (x: any) => x && String(x).trim() && String(x).trim() !== '-'
  )
  return parts.length ? parts.join(' / ') : (u.department || '未登记单位')
}

async function loadUsers() {
  loading.value = true
  try {
    // 空串一律不传：空串会被后端当作有效条件去匹配
    const params: Record<string, any> = {}
    for (const [k, v] of Object.entries(searchQuery)) {
      if (typeof v === 'string' && v.trim()) params[k] = v.trim()
    }
    if (params.status !== undefined) params.status = Number(params.status)

    const res: any = await getUsers(params)
    users.value = (res.data || []).map((u: any) => ({
      id: u.id,
      username: u.loginName,
      realName: u.realName || '-',
      role: ROLE_LABEL[u.role] || u.role || '未分配',
      roleCode: u.role,
      department: u.department || '-',
      unitPath: unitPathOf(u),
      lastLogin: u.lastLogin ? String(u.lastLogin).replace('T', ' ').slice(0, 16) : '-',
      active: u.status === 1,
      // 编辑弹窗回填要用：这几列不在表格里展示，但保存时要原样带回去，
      // 否则「只改电话」会把单位/岗位静默清空（updateById 不写 null，但空串会写）
      post: u.post || '',
      phone: u.phone || '',
      email: u.email || '',
      unitLevel1: u.unitLevel1 || '',
      unitLevel2: u.unitLevel2 || '',
      unitLevel3: u.unitLevel3 || '',
      unitLevel4: u.unitLevel4 || ''
    }))
  } catch {
    /* 拦截器已提示 */
  } finally {
    loading.value = false
  }
}

/**
 * 列表数据直接来自服务端。
 *
 * 原来这里还有一个 computed 在前端 filter：那样只能筛已加载的一批，
 * 「共 N 条」与实际展示条数会不一致，且改条件必须先把全量拉回来。
 * 现在条件都下推到后端，这里保留一个 computed 只是为了让模板引用不变。
 */
const filteredUsers = computed(() => users.value)

onMounted(() => {
  loadUsers()
})

const ORG_DISABLED_HINT = '组织架构维护尚未接入后端，当前树为展示用途'

function addOrg() {
  notify.warning('组织架构暂不可维护', ORG_DISABLED_HINT, 'org-disabled')
}
function handleEditOrg(data: any) {
  if (!orgEditable) {
    notify.warning('组织架构暂不可维护', ORG_DISABLED_HINT, 'org-disabled')
    return
  }
  editOrgForm.value = { ...data }
  orgDialogVisible.value = true
}
function saveOrg() {
  // 保留原实现但不连通 UI：真接入后把 orgEditable 打开即可
  const updateNode = (data: any[]) => {
    for (let i = 0; i < data.length; i++) {
      if (data[i].id === editOrgForm.value.id) {
        data[i].label = editOrgForm.value.label
        return true
      }
      if (data[i].children && updateNode(data[i].children)) return true
    }
    return false
  }
  updateNode(orgData.value)
  orgDialogVisible.value = false
}
function deleteOrg(data: any) {
  notify.warning('组织架构暂不可维护', ORG_DISABLED_HINT, 'org-disabled')
}
function addUser() {
  // 后端有 POST /auth/users，但需要一个"新增账户"表单（账号/口令/角色/单位）。
  // 当前页面没有这个表单，直接弹"功能开发中"比假装做出来更诚实。
  notify.warning('新增账户暂不可用', '需要填写账号与初始口令的表单尚未提供')
}
function editUser(user: any) {
  // 编辑走真实接口（不含口令）：把当前行回填到表单
  editUserForm.value = {
    id: user.id,
    username: user.username,
    realName: user.realName === '-' ? '' : user.realName,
    roleCode: user.roleCode || '',
    department: user.department === '-' ? '' : user.department,
    post: user.post || '',
    phone: user.phone || '',
    email: user.email || '',
    unitLevel1: user.unitLevel1 || '',
    unitLevel2: user.unitLevel2 || '',
    unitLevel3: user.unitLevel3 || '',
    unitLevel4: user.unitLevel4 || ''
  }
  userDialogVisible.value = true
}

async function saveUser() {
  if (!editUserForm.value.id) return
  userSaving.value = true
  try {
    await updateUser(editUserForm.value.id, {
      realName: editUserForm.value.realName,
      role: editUserForm.value.roleCode,
      department: editUserForm.value.department,
      post: editUserForm.value.post,
      phone: editUserForm.value.phone,
      email: editUserForm.value.email,
      unitLevel1: editUserForm.value.unitLevel1,
      unitLevel2: editUserForm.value.unitLevel2,
      unitLevel3: editUserForm.value.unitLevel3,
      unitLevel4: editUserForm.value.unitLevel4
    })
    notify.success('账户信息已保存')
    userDialogVisible.value = false
    // 必须重新拉列表：只改本地行会和服务端不一致（尤其角色标签要按枚举重新映射）
    await loadUsers()
  } catch {
    // 拦截器已提示
  } finally {
    userSaving.value = false
  }
}

/** 点查询：条件交给后端，不再在前端数组上过滤 */
function handleFilter() { loadUsers() }

/** 重置：清空全部条件后再查，避免残留旧条件 */
function handleReset() {
  searchQuery.keyword = ''
  searchQuery.role = ''
  searchQuery.status = ''
  searchQuery.unit = ''
  loadUsers()
}

/**
 * 启用/禁用：真实调用后端。
 *
 * 这里必须处理"请求失败要把开关拨回去"——el-switch 是 v-model 双向绑定，
 * 用户一点，UI 就已经变成新状态了。如果请求失败还留在新状态，
 * 页面显示"已禁用"而实际仍可登录，这比不提示更危险。
 */
async function toggleUser(user: any) {
  const target = user.active ? 1 : 0
  try {
    await updateUserStatus(user.id, target)
    notify.success(target === 1 ? '已启用该账户' : '已禁用该账户', undefined, 'user-status')
  } catch {
    user.active = !user.active // 回滚 UI 到服务端真实状态
  }
}

function getRoleType(role: string) {
  if (role.includes('管理')) return 'danger'
  if (role.includes('研发')) return 'success'
  return 'info'
}

async function confirmDelete(user: any) {
  try {
    await ElMessageBox.confirm(`确定要永久删除用户 ${user.username} 吗？`, '安全警告', {
      confirmButtonText: '确定删除',
      cancelButtonText: '取消',
      type: 'warning',
      customClass: 'elite-message-box'
    })
  } catch {
    // 用户点了取消：ElMessageBox 以 reject 表达取消，这里不该提示错误
    return
  }
  try {
    await deleteUser(user.id)
    notify.success('用户已移除')
    await loadUsers()
  } catch {
    // 拦截器已提示
  }
}
</script>

<style scoped>
.filter-panel-elite {
  padding: 24px;
}

.elite-form-inline {
  display: flex;
  align-items: center;
  gap: 16px;
}

.form-hint {
  margin-top: 4px;
  font-size: 12px;
  line-height: 1.5;
  color: var(--text-muted);
}

.elite-search-input-lg :deep(.el-input__wrapper) {
  width: 280px;
  border-radius: 12px !important;
  background: var(--bg-pale) !important;
}

.elite-select { width: 160px; }
.elite-select :deep(.el-input__wrapper) {
  width: 100%;
  border-radius: 12px !important;
}

.tree-panel-elite {
  min-height: calc(100vh - 240px);
  padding: 6px 8px;
}

.table-panel-elite {
  min-height: calc(100vh - 240px);
  padding: 0;
}

.elite-search-input :deep(.el-input__wrapper) {
  background: var(--bg-pale) !important;
  border-radius: 12px !important;
  box-shadow: none !important;
  padding: 0 16px !important;
}

.elite-tree {
  margin-top: 12px;
}

.elite-tree-node {
  flex: 1;
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 8px 4px;
}

.node-label {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 14px;
  font-weight: 500;
  color: var(--text-primary);
}

.folder-icon {
  color: #94A3B8;
  font-size: 16px;
}

.node-actions-fade {
  opacity: 0;
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
  display: flex;
  gap: 8px;
  transform: translateX(10px);
}

.elite-tree-node:hover .node-actions-fade {
  opacity: 1;
  transform: translateX(0);
}

.user-cell {
  display: flex;
  align-items: center;
}

.action-icons {
  display: flex;
  justify-content: center;
  gap: 8px;
}

.elite-tag {
  border-radius: 6px;
  font-weight: 700;
  font-size: 11px;
}

.border-header {
  padding: var(--space-xl);
  border-bottom: 1px solid var(--card-border);
  margin-bottom: 20px;
}

.table-wrapper {
  padding: 0 var(--space-xl);
}

.text-primary-bold {
  font-weight: 700;
  color: var(--text-primary);
}

.text-muted-sm {
  font-size: 13px;
  color: var(--text-muted);
}

.role-badge {
  display: inline-flex;
  padding: 4px 12px;
  border-radius: 8px;
  font-size: 11px;
  font-weight: 700;
  text-transform: uppercase;
  letter-spacing: 0.02em;
}

.role-badge.superadmin { background: #EEF2FF; color: #4F46E5; }
.role-badge.developer { background: #ECFDF5; color: #10B981; }
.role-badge.secoperator { background: #FFFBEB; color: #D97706; }

.table-ops {
  display: flex;
  align-items: center;
}

.op-btn {
  font-weight: 700;
  font-size: 13px;
}

.pagination-container {
  padding: 24px var(--space-xl);
  display: flex;
  justify-content: flex-end;
}

/* Tree Override */
:deep(.el-tree-node__content) {
  height: auto !important;
  border-radius: 10px;
  margin: 1px 0;
  transition: all 0.2s;
}

:deep(.el-tree-node__content:hover) {
  background: var(--bg-pale) !important;
}

:deep(.el-tree-node.is-current > .el-tree-node__content) {
  background: rgba(79, 70, 229, 0.08) !important;
}

:deep(.el-tree-node.is-current > .el-tree-node__content .node-label) {
  color: var(--primary-color);
  font-weight: 700;
}
</style>
