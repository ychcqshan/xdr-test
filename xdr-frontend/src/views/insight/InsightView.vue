<template>
  <div class="insight-page">
    <!-- ============ 左：会话列表 ============ -->
    <aside class="pane sessions">
      <div class="pane-head">
        <div class="brand">
          <span class="live-dot"></span>
          <span>运营问答</span>
        </div>
        <el-button size="small" class="new-btn" @click="startNewSession">
          <el-icon><Plus /></el-icon> 新建
        </el-button>
      </div>

      <div class="search-box">
        <el-input
          v-model="keyword"
          size="small"
          placeholder="搜索会话标题"
          clearable
          :prefix-icon="Search"
          @input="onSearchInput"
        />
      </div>

      <div class="sess-list" v-loading="loadingSessions">
        <div
          v-for="s in sessions"
          :key="s.id"
          class="sess-item"
          :class="{ on: s.id === currentId }"
          @click="openSession(s.id)"
        >
          <div class="sess-top">
            <span class="sess-title">{{ s.title }}</span>
            <el-popconfirm
              title="删除该会话？消息会保留在审计库"
              confirm-button-text="删除"
              cancel-button-text="取消"
              @confirm="removeSession(s.id)"
            >
              <template #reference>
                <span class="sess-del" @click.stop>×</span>
              </template>
            </el-popconfirm>
          </div>
          <div class="sess-meta">
            <span class="role-tag">{{ roleName(s.agentRole) }}</span>
            <span class="dot">·</span>
            <span>{{ shortTime(s.lastActiveAt) }}</span>
            <span class="dot">·</span>
            <span>{{ s.messageCount }} 条</span>
          </div>
        </div>

        <div v-if="!loadingSessions && !sessions.length" class="sess-empty">
          <p>还没有会话</p>
          <p class="hint">输入一个问题会自动创建</p>
        </div>
      </div>
    </aside>

    <!-- ============ 中：对话区 ============ -->
    <main class="pane chat">
      <div class="chat-head">
        <div class="ch-left">
          <h3>{{ currentSession?.title || '新的分析会话' }}</h3>
          <div class="ch-sub">
            <span class="role-badge">{{ currentRoleName }}</span>
            <span v-if="boundLabel" class="bound-badge">
              <el-icon><Link /></el-icon> {{ boundLabel }}
            </span>
            <span class="mode-badge" :title="modeTip">规则模式</span>
          </div>
        </div>
        <div class="ch-right">
          <el-button text size="small" @click="openBindDialog">
            <el-icon><SetUp /></el-icon> 关联对象
          </el-button>
        </div>
      </div>

      <div class="chat-body" ref="bodyRef">
        <!-- 欢迎态 -->
        <div v-if="!messages.length && !sending" class="welcome">
          <div class="welcome-title">从哪开始？</div>
          <p class="welcome-sub">
            我不做自由聊天：每条回答都固定给出「结论 · 依据 · 动作」，并列出实际执行的查询。
            所有处置动作只提方案，执行需人工确认。
          </p>
          <div class="sugs">
            <button v-for="q in currentRole.suggestions" :key="q" class="sug" @click="send(q)">
              {{ q }}
            </button>
          </div>
          <div class="welcome-tip">
            <el-icon><InfoFilled /></el-icon>
            当前角色：{{ currentRoleName }}。{{ currentRole.scope }}
          </div>
        </div>

        <!-- 消息流 -->
        <div v-for="m in messages" :key="m.id" class="msg" :class="m.role">
          <template v-if="m.role === 'user'">
            <div class="bubble-user">{{ m.content }}</div>
          </template>

          <template v-else>
            <div class="answer">
              <div class="ans-head">
                <span class="conf" :class="confClass(m.confidence)">
                  置信度 {{ m.confidence ?? 0 }}%
                </span>
                <span class="tag-intent">{{ intentLabel(m.intent) }}</span>
                <span class="tag-role">{{ roleName(m.agentRole) }}</span>
                <span class="ans-dur">{{ m.durationMs ?? 0 }} ms</span>
              </div>

              <div class="ans-conclusion">{{ m.content }}</div>
              <div class="ans-body" v-html="mdToHtml(m.answer || '')"></div>

              <!-- 执行过程（可折叠） -->
              <details class="steps" v-if="m.steps && m.steps.length">
                <summary>
                  执行过程 · {{ m.steps.length }} 步
                  <span class="steps-sum">全部为预置只读查询</span>
                </summary>
                <div class="step" v-for="st in m.steps" :key="st.seq">
                  <span class="step-seq">{{ st.seq }}</span>
                  <span class="step-label">{{ st.label }}</span>
                  <code class="step-ref">{{ st.queryRef }}</code>
                  <span class="step-status" :class="st.status">{{ stepText(st.status) }}</span>
                  <span class="step-cost">{{ st.costMs }}ms</span>
                </div>
              </details>

              <!-- 依据 -->
              <div class="ev-block" v-if="m.evidence && m.evidence.length">
                <div class="block-title">依据</div>
                <div class="ev" v-for="(e, i) in m.evidence" :key="i" :class="e.status">
                  <span class="ev-dot"></span>
                  <div class="ev-main">
                    <div class="ev-title">
                      {{ e.title }}
                      <span class="ev-src">{{ e.source }} · {{ e.queryRef }} · {{ e.time }}</span>
                    </div>
                    <div class="ev-detail">{{ e.detail }}</div>
                  </div>
                  <span class="ev-hits" v-if="e.hits > 0">{{ e.hits }}</span>
                </div>
              </div>

              <!-- 动作 -->
              <div class="act-block" v-if="m.actions && m.actions.length">
                <div class="block-title">待确认动作</div>
                <div class="acts">
                  <button
                    v-for="a in m.actions"
                    :key="a.id"
                    class="act"
                    @click="confirmAction(a)"
                  >
                    <span class="act-label">{{ a.label }}</span>
                    <span class="act-risk" :class="a.risk">{{ a.risk }}风险</span>
                  </button>
                </div>
              </div>
            </div>
          </template>
        </div>

        <!-- 生成中 -->
        <div v-if="sending" class="msg assistant">
          <div class="answer thinking">
            <span class="pulse"></span>
            正在执行预置查询并装配依据…
          </div>
        </div>
      </div>

      <!-- 输入区 -->
      <div class="chat-foot">
        <div class="chips" v-if="enabledSkills.length">
          <span class="chip" v-for="sk in enabledSkills" :key="sk.id">
            {{ sk.name }}
            <i @click="switchSkill(sk, false)">×</i>
          </span>
        </div>
        <div class="input-wrap">
          <el-input
            v-model="draft"
            type="textarea"
            :rows="2"
            resize="none"
            placeholder="问点什么，例如：这台终端最近有没有可疑外联？"
            @keydown.enter.exact.prevent="onEnter"
          />
          <el-button
            type="primary"
            class="send-btn"
            :loading="sending"
            :disabled="!draft.trim()"
            @click="send()"
          >
            发送
          </el-button>
        </div>
        <div class="foot-hint">Enter 发送 · Shift + Enter 换行 · 动作需人工确认后才执行</div>
      </div>
    </main>

    <!-- ============ 右：角色 / 上下文 / Skill ============ -->
    <aside class="pane side">
      <div class="side-block">
        <div class="side-title">智能体</div>
        <div
          v-for="r in roles"
          :key="r.id"
          class="role-card"
          :class="{ on: r.id === currentRoleId }"
          @click="switchRole(r.id)"
        >
          <div class="rc-top">
            <span class="rc-name">{{ r.name }}</span>
            <span class="rc-check" v-if="r.id === currentRoleId">✓</span>
          </div>
          <div class="rc-tag">{{ r.tagline }}</div>
        </div>
      </div>

      <div class="side-block">
        <div class="side-title">会话上下文</div>
        <div class="ctx-row">
          <span>关联对象</span>
          <b :class="{ muted: !boundLabel }">{{ boundLabel || '未绑定' }}</b>
        </div>
        <div class="ctx-row">
          <span>回答角色</span>
          <b>{{ currentRoleName }}</b>
        </div>
        <div class="ctx-row">
          <span>数据范围</span>
          <b class="muted">{{ boundLabel ? '该终端 + 全网对照' : '仅全网聚合' }}</b>
        </div>
        <el-button text size="small" class="ctx-btn" @click="openBindDialog">
          更换关联对象
        </el-button>
      </div>

      <div class="side-block grow">
        <div class="side-title">
          Skill
          <span class="muted">{{ enabledSkills.length }} / {{ skills.length }}</span>
        </div>
        <div class="sk" v-for="sk in skills" :key="sk.id">
          <div class="sk-main">
            <div class="sk-name">
              {{ sk.name }}
              <span class="perm" :class="sk.permission">{{ permText(sk.permission) }}</span>
            </div>
            <div class="sk-desc">{{ sk.desc }}</div>
            <div class="sk-ref">{{ sk.queryRef }}</div>
          </div>
          <el-switch
            :model-value="sk.enabled"
            size="small"
            @change="(v: any) => switchSkill(sk, !!v)"
          />
        </div>
      </div>
    </aside>

    <!-- 关联对象对话框 -->
    <el-dialog v-model="bindVisible" title="关联对象" width="460px" class="elite-dialog">
      <el-form label-position="top" class="elite-form">
        <el-form-item label="对象类型">
          <el-select v-model="bindForm.type" placeholder="选择类型" style="width: 100%">
            <el-option label="终端（AGENT）" value="AGENT" />
            <el-option label="告警（ALERT）" value="ALERT" />
            <el-option label="基线（BASELINE）" value="BASELINE" />
            <el-option label="不绑定" value="" />
          </el-select>
        </el-form-item>
        <el-form-item label="对象 ID" v-if="bindForm.type">
          <el-input v-model="bindForm.id" placeholder="例如 AGENT-8F2A1C（可从资产页复制）" />
        </el-form-item>
        <el-form-item label="显示名称（可选）" v-if="bindForm.type">
          <el-input v-model="bindForm.label" placeholder="例如 研发-张三-PC" />
        </el-form-item>
      </el-form>
      <div class="bind-tip">
        绑定后，回答会针对该对象取数；未绑定时只做全网聚合，并明确说明"无法出具单机结论"。
      </div>
      <template #footer>
        <el-button @click="bindVisible = false">取消</el-button>
        <el-button type="primary" @click="applyBind">确定</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, ref, watch } from 'vue'
import { ElMessage, ElMessageBox } from 'element-plus'
import { Plus, Search, Link, SetUp, InfoFilled } from '@element-plus/icons-vue'
import {
  listSessions, createSession, getSession, updateSession, deleteSession,
  ask, getAgents, getSkills, toggleSkill
} from '@/api/insight'
import type { AgentRoleVo, ChatSession, MessageView, SkillVo, ActionItem } from '@/api/insight'

const sessions = ref<ChatSession[]>([])
const messages = ref<MessageView[]>([])
const roles = ref<AgentRoleVo[]>([])
const skills = ref<SkillVo[]>([])

const currentId = ref('')
const currentSession = ref<ChatSession | null>(null)
const currentRoleId = ref('threat')
const keyword = ref('')
const draft = ref('')
const sending = ref(false)
const loadingSessions = ref(false)
const bodyRef = ref<HTMLElement | null>(null)
const bindVisible = ref(false)
const bindForm = ref<{ type: string; id: string; label: string }>({ type: '', id: '', label: '' })

const defaultRole: AgentRoleVo = {
  id: 'threat', name: '威胁分析专家', tagline: '', scope: '', forbidden: '', skills: [], suggestions: []
}

const currentRole = computed(() => roles.value.find(r => r.id === currentRoleId.value) || defaultRole)
const currentRoleName = computed(() => currentRole.value.name)
const enabledSkills = computed(() => skills.value.filter(s => s.enabled))
const boundLabel = computed(() => {
  const s = currentSession.value
  if (!s || !s.boundId) return ''
  return s.boundLabel || s.boundId
})
const modeTip = '当前为规则模式：意图识别、取数、装配全部是确定性代码，模型只负责措辞且尚未接入'

const roleMap: Record<string, string> = {
  overview: '运营总览', threat: '威胁分析', response: '应急处置', compliance: '基线合规'
}
const intentMap: Record<string, string> = {
  OVERVIEW: '整体态势', ASSET: '资产盘查', INTRUSION: '失陷研判',
  RESPONSE: '处置编排', BASELINE: '基线偏差', COMPLIANCE: '合规缺口',
  POLICY: '策略生效', UNKNOWN: '通用咨询'
}

function roleName(id?: string) { return id ? (roleMap[id] || id) : '—' }
function intentLabel(v?: string) { return v ? (intentMap[v] || v) : '—' }
function permText(p: string) { return p === 'read' ? '只读' : p === 'confirm' ? '需确认' : '禁止' }
function stepText(s: string) {
  return s === 'ok' ? '命中' : s === 'empty' ? '无数据' : s === 'skipped' ? '跳过' : '失败'
}

function confClass(v?: number) {
  const n = v ?? 0
  if (n >= 80) return 'high'
  if (n >= 60) return 'mid'
  return 'low'
}

function shortTime(t?: string) {
  if (!t) return ''
  const s = String(t).replace('T', ' ')
  return s.length >= 16 ? s.slice(5, 16) : s
}

/** 轻量渲染：只处理加粗与段落换行。不引入 markdown 库，也不允许 HTML 透传 */
function mdToHtml(text: string) {
  if (!text) return ''
  const esc = text
    .replace(/&/g, '&amp;')
    .replace(/</g, '&lt;')
    .replace(/>/g, '&gt;')
  const bold = esc.replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
  return bold
    .split(/\n{2,}/)
    .map(p => `<p>${p.replace(/\n/g, '<br>')}</p>`)
    .join('')
}

function scrollBottom() {
  nextTick(() => {
    const el = bodyRef.value
    if (el) el.scrollTop = el.scrollHeight
  })
}

// ---------------- 数据加载 ----------------

async function loadSessions() {
  loadingSessions.value = true
  try {
    const resp: any = await listSessions({ keyword: keyword.value || undefined, page: 1, size: 40 })
    sessions.value = resp?.data?.records || []
  } finally {
    loadingSessions.value = false
  }
}

async function loadRolesAndSkills() {
  try {
    const [a, s]: any[] = await Promise.all([getAgents(), getSkills()])
    roles.value = a?.data || []
    skills.value = s?.data || []
  } catch { /* 拦截器已提示 */ }
}

let searchTimer: any = null
function onSearchInput() {
  clearTimeout(searchTimer)
  searchTimer = setTimeout(loadSessions, 350)
}

async function openSession(id: string) {
  if (sending.value) return
  currentId.value = id
  const resp: any = await getSession(id)
  const data = resp?.data || {}
  currentSession.value = data.session || null
  messages.value = data.messages || []
  if (data.session?.agentRole) currentRoleId.value = data.session.agentRole
  scrollBottom()
}

function startNewSession() {
  if (sending.value) return
  currentId.value = ''
  currentSession.value = null
  messages.value = []
  draft.value = ''
}

async function removeSession(id: string) {
  await deleteSession(id)
  ElMessage.success('会话已删除')
  if (currentId.value === id) startNewSession()
  await loadSessions()
}

// ---------------- 发送 ----------------

async function ensureSession(): Promise<string> {
  if (currentId.value) return currentId.value
  const payload: Record<string, any> = { agentRole: currentRoleId.value }
  if (bindForm.value.type && bindForm.value.id) {
    payload.boundType = bindForm.value.type
    payload.boundId = bindForm.value.id
    payload.boundLabel = bindForm.value.label
  }
  const resp: any = await createSession(payload)
  const s = resp?.data as ChatSession
  currentId.value = s.id
  currentSession.value = s
  await loadSessions()
  return s.id
}

async function send(text?: string) {
  const content = (text ?? draft.value).trim()
  if (!content || sending.value) return
  sending.value = true
  draft.value = ''

  try {
    const sid = await ensureSession()
    const resp: any = await ask(sid, { content, role: currentRoleId.value })
    const data = resp?.data || {}
    if (data.userMessage) messages.value.push(data.userMessage)
    if (data.message) messages.value.push(data.message)
    if (data.session) currentSession.value = data.session
    scrollBottom()
    await loadSessions()
  } catch (e: any) {
    // 拦截器已提示；把问题回填，避免用户重打
    draft.value = content
  } finally {
    sending.value = false
  }
}

function onEnter() {
  send()
}

// ---------------- 角色 / Skill / 绑定 ----------------

async function switchRole(id: string) {
  currentRoleId.value = id
  if (currentId.value) {
    try {
      const resp: any = await updateSession(currentId.value, { agentRole: id })
      currentSession.value = resp?.data || currentSession.value
    } catch { /* 拦截器已提示 */ }
  }
  ElMessage.success(`已切换到「${roleName(id)}」，会话上下文保留`)
}

async function switchSkill(sk: SkillVo, enabled: boolean) {
  try {
    await toggleSkill(sk.id, enabled)
    sk.enabled = enabled
    ElMessage.success(`已${enabled ? '启用' : '关闭'} Skill「${sk.name}」`)
  } catch { /* 拦截器已提示 */ }
}

function openBindDialog() {
  const s = currentSession.value
  bindForm.value = {
    type: s?.boundType || '',
    id: s?.boundId || '',
    label: s?.boundLabel || ''
  }
  bindVisible.value = true
}

async function applyBind() {
  const f = bindForm.value
  if (f.type && !f.id.trim()) {
    ElMessage.warning('绑定终端需要填写对象 ID')
    return
  }
  if (!currentId.value) {
    // 还没建会话：先记在本地，建会话时带上
    bindVisible.value = false
    ElMessage.success(f.type ? '已记录关联对象，创建会话时生效' : '已取消绑定')
    return
  }
  const resp: any = await updateSession(currentId.value, {
    boundType: f.type,
    boundId: f.type ? f.id.trim() : null,
    boundLabel: f.type ? (f.label.trim() || f.id.trim()) : null
  })
  currentSession.value = resp?.data || currentSession.value
  bindVisible.value = false
  ElMessage.success(f.type ? '已关联对象，下一次提问将按该对象取数' : '已解除绑定')
}

function confirmAction(a: ActionItem) {
  ElMessageBox.alert(
    `${a.label}\n\n风险等级：${a.risk}\n影响面：${a.impact}\n\n` +
    '当前版本只产出方案，不执行动作。动作确认与审计在下一阶段接入，' +
    '在那之前请到对应页面（告警处置 / 远程升级）手动操作。',
    '动作需人工确认',
    { confirmButtonText: '知道了', type: 'warning' }
  )
}

watch(currentRoleId, () => { /* 角色切换由 switchRole 统一处理（需同步到会话） */ })

onMounted(async () => {
  await loadRolesAndSkills()
  await loadSessions()
  const first: ChatSession | undefined = sessions.value[0]
  if (first) {
    await openSession(first.id)
  }
})
</script>

<style scoped>
.insight-page {
  display: grid;
  grid-template-columns: 232px minmax(0, 1fr) 284px;
  height: calc(100vh - 64px);
  background: var(--bg-color);
  gap: 1px;
}

.pane {
  background: #fff;
  display: flex;
  flex-direction: column;
  min-height: 0;
}

/* ---------- 左：会话列表 ---------- */
.sessions {
  border-right: 1px solid var(--card-border);
  background: #FCFDFF;
}

.pane-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 16px 14px 10px;
}

.brand {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13px;
  font-weight: 800;
  color: var(--text-primary);
  letter-spacing: -0.01em;
}

.live-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #10b981;
  box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.16);
}

.new-btn {
  border-radius: 10px;
  font-size: 12px;
  font-weight: 700;
}

.search-box {
  padding: 0 14px 10px;
}

.sess-list {
  flex: 1;
  overflow-y: auto;
  padding: 0 8px 12px;
}

.sess-item {
  padding: 9px 10px;
  border-radius: 12px;
  cursor: pointer;
  transition: all 0.18s ease;
  margin-bottom: 2px;
}

.sess-item:hover {
  background: #F1F5F9;
}

.sess-item.on {
  background: #EEF2FF;
  box-shadow: inset 3px 0 0 var(--primary-color);
}

.sess-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 6px;
}

.sess-title {
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sess-del {
  font-size: 14px;
  color: var(--text-light);
  opacity: 0;
  transition: opacity 0.15s;
  padding: 0 2px;
  line-height: 1;
}

.sess-item:hover .sess-del { opacity: 1; }
.sess-del:hover { color: #EF4444; }

.sess-meta {
  display: flex;
  align-items: center;
  gap: 4px;
  margin-top: 4px;
  font-size: 10.5px;
  color: var(--text-light);
}

.role-tag {
  color: var(--primary-color);
  background: rgba(79, 70, 229, 0.08);
  padding: 1px 5px;
  border-radius: 5px;
  font-weight: 600;
}

.sess-empty {
  text-align: center;
  padding: 40px 10px;
  color: var(--text-light);
  font-size: 12px;
}

.sess-empty .hint {
  margin-top: 4px;
  font-size: 11px;
  color: var(--text-light);
}

/* ---------- 中：对话区 ---------- */
.chat {
  background: #fff;
}

.chat-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  padding: 14px 22px;
  border-bottom: 1px solid var(--card-border);
  gap: 12px;
}

.ch-left h3 {
  margin: 0;
  font-size: 15px;
  font-weight: 800;
  color: var(--text-primary);
  letter-spacing: -0.01em;
}

.ch-sub {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
  flex-wrap: wrap;
}

.role-badge {
  font-size: 11px;
  font-weight: 700;
  color: var(--primary-color);
  background: rgba(79, 70, 229, 0.08);
  padding: 2px 8px;
  border-radius: 6px;
}

.bound-badge {
  display: inline-flex;
  align-items: center;
  gap: 4px;
  font-size: 11px;
  color: var(--text-secondary);
  background: #F1F5F9;
  padding: 2px 8px;
  border-radius: 6px;
}

.mode-badge {
  font-size: 11px;
  color: #B45309;
  background: #FEF3C7;
  padding: 2px 8px;
  border-radius: 6px;
  cursor: help;
}

.chat-body {
  flex: 1;
  overflow-y: auto;
  padding: 22px 22px 8px;
  min-height: 0;
}

/* 欢迎态 */
.welcome {
  max-width: 640px;
  margin: 8vh auto 0;
  text-align: left;
}

.welcome-title {
  font-size: 24px;
  font-weight: 800;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.welcome-sub {
  margin: 10px 0 20px;
  font-size: 13px;
  line-height: 1.75;
  color: var(--text-muted);
}

.sugs {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.sug {
  text-align: left;
  padding: 11px 14px;
  border-radius: 12px;
  border: 1px solid var(--card-border);
  background: #fff;
  font-size: 12.5px;
  color: var(--text-secondary);
  cursor: pointer;
  transition: all 0.18s;
}

.sug:hover {
  border-color: rgba(79, 70, 229, 0.35);
  background: #FAFBFF;
  color: var(--text-primary);
  transform: translateX(2px);
}

.welcome-tip {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin-top: 20px;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--text-light);
}

/* 消息 */
.msg { margin-bottom: 18px; display: flex; }
.msg.user { justify-content: flex-end; }

.bubble-user {
  max-width: 76%;
  background: linear-gradient(135deg, #4F46E5, #3B82F6);
  color: #fff;
  padding: 10px 14px;
  border-radius: 14px 14px 4px 14px;
  font-size: 13px;
  line-height: 1.65;
  white-space: pre-wrap;
  box-shadow: 0 6px 16px -6px rgba(79, 70, 229, 0.4);
}

.answer {
  width: 100%;
  border: 1px solid var(--card-border);
  border-radius: 16px;
  padding: 14px 16px;
  background: #fff;
  box-shadow: 0 6px 20px -14px rgba(15, 23, 42, 0.16);
}

.answer.thinking {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-muted);
}

.pulse {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--primary-color);
  animation: blink 1.1s ease-in-out infinite;
}

@keyframes blink {
  0%, 100% { opacity: 1; }
  50% { opacity: 0.25; }
}

.ans-head {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.conf {
  font-size: 11px;
  font-weight: 700;
  padding: 2px 7px;
  border-radius: 6px;
}

.conf.high { color: #047857; background: #D1FAE5; }
.conf.mid { color: #B45309; background: #FEF3C7; }
.conf.low { color: #B91C1C; background: #FEE2E2; }

.tag-intent, .tag-role {
  font-size: 11px;
  color: var(--text-muted);
  background: #F8FAFC;
  border: 1px solid var(--card-border);
  padding: 2px 7px;
  border-radius: 6px;
}

.ans-dur {
  margin-left: auto;
  font-size: 10.5px;
  color: var(--text-light);
  font-variant-numeric: tabular-nums;
}

.ans-conclusion {
  font-size: 14.5px;
  font-weight: 700;
  line-height: 1.55;
  color: var(--text-primary);
  padding-bottom: 10px;
  border-bottom: 1px dashed var(--card-border);
  margin-bottom: 10px;
}

.ans-body {
  font-size: 12.8px;
  line-height: 1.8;
  color: var(--text-secondary);
}

.ans-body :deep(p) { margin: 0 0 9px; }
.ans-body :deep(p:last-child) { margin-bottom: 0; }
.ans-body :deep(strong) { color: var(--text-primary); font-weight: 700; }

/* 执行过程 */
.steps {
  margin-top: 12px;
  border: 1px solid var(--card-border);
  border-radius: 10px;
  padding: 8px 11px;
  background: #FCFDFF;
}

.steps summary {
  cursor: pointer;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--text-secondary);
  list-style: none;
  display: flex;
  align-items: center;
  gap: 8px;
}

.steps summary::-webkit-details-marker { display: none; }

.steps-sum {
  font-weight: 400;
  color: var(--text-light);
  font-size: 10.5px;
}

.step {
  display: grid;
  grid-template-columns: 18px minmax(0, 1fr) auto auto 46px;
  align-items: center;
  gap: 8px;
  padding: 5px 0;
  border-top: 1px dashed rgba(226, 232, 240, 0.7);
  font-size: 11px;
  color: var(--text-muted);
  margin-top: 5px;
}

.step-seq {
  width: 18px;
  height: 18px;
  border-radius: 5px;
  background: #EEF2FF;
  color: var(--primary-color);
  font-weight: 700;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 10px;
}

.step-label {
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.step-ref {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 10px;
  color: var(--text-light);
  background: #F8FAFC;
  padding: 1px 5px;
  border-radius: 4px;
}

.step-status { font-size: 10px; font-weight: 700; }
.step-status.ok { color: #047857; }
.step-status.empty { color: #B45309; }
.step-status.failed { color: #B91C1C; }
.step-status.skipped { color: var(--text-light); }

.step-cost {
  text-align: right;
  font-variant-numeric: tabular-nums;
  color: var(--text-light);
  font-size: 10px;
}

/* 依据 */
.ev-block, .act-block { margin-top: 12px; }

.block-title {
  font-size: 11px;
  font-weight: 800;
  color: var(--text-muted);
  letter-spacing: 0.04em;
  margin-bottom: 7px;
}

.ev {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 7px 9px;
  border-radius: 9px;
  border: 1px solid var(--card-border);
  margin-bottom: 6px;
  background: #fff;
}

.ev-dot {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  margin-top: 5px;
  flex-shrink: 0;
  background: #10b981;
}

.ev.empty .ev-dot { background: #F59E0B; }
.ev.failed .ev-dot { background: #EF4444; }
.ev.denied .ev-dot { background: #94A3B8; }

.ev.empty { background: #FFFBEB; border-color: #FDE68A; }
.ev.failed { background: #FEF2F2; border-color: #FECACA; }

.ev-main { flex: 1; min-width: 0; }

.ev-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-primary);
  display: flex;
  align-items: baseline;
  gap: 6px;
  flex-wrap: wrap;
}

.ev-src {
  font-weight: 500;
  font-size: 10px;
  color: var(--text-light);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
}

.ev-detail {
  font-size: 11.5px;
  color: var(--text-muted);
  line-height: 1.6;
  margin-top: 2px;
}

.ev-hits {
  font-size: 10.5px;
  font-weight: 700;
  color: var(--text-secondary);
  background: #F1F5F9;
  padding: 1px 6px;
  border-radius: 5px;
  flex-shrink: 0;
}

/* 动作 */
.acts { display: flex; flex-wrap: wrap; gap: 8px; }

.act {
  display: inline-flex;
  align-items: center;
  gap: 7px;
  padding: 7px 12px;
  border-radius: 10px;
  border: 1px solid rgba(79, 70, 229, 0.28);
  background: #F5F7FF;
  color: var(--primary-color);
  font-size: 12px;
  font-weight: 700;
  cursor: pointer;
  transition: all 0.18s;
}

.act:hover {
  background: #EEF2FF;
  border-color: rgba(79, 70, 229, 0.5);
  transform: translateY(-1px);
}

.act-risk {
  font-size: 10px;
  font-weight: 700;
  padding: 1px 5px;
  border-radius: 4px;
}

.act-risk.高 { color: #B91C1C; background: #FEE2E2; }
.act-risk.中 { color: #B45309; background: #FEF3C7; }
.act-risk.低 { color: #047857; background: #D1FAE5; }

/* 输入区 */
.chat-foot {
  border-top: 1px solid var(--card-border);
  padding: 10px 22px 12px;
  background: #fff;
}

.chips {
  display: flex;
  gap: 6px;
  flex-wrap: wrap;
  margin-bottom: 8px;
}

.chip {
  display: inline-flex;
  align-items: center;
  gap: 5px;
  font-size: 10.5px;
  font-weight: 600;
  color: var(--primary-color);
  background: rgba(79, 70, 229, 0.07);
  padding: 2px 7px;
  border-radius: 6px;
}

.chip i {
  cursor: pointer;
  font-style: normal;
  opacity: 0.6;
}

.chip i:hover { opacity: 1; color: #EF4444; }

.input-wrap {
  display: flex;
  gap: 10px;
  align-items: flex-end;
}

.input-wrap :deep(.el-textarea__inner) {
  border-radius: 12px;
  font-size: 13px;
  line-height: 1.7;
  padding: 10px 12px;
  box-shadow: none;
  border-color: var(--card-border);
}

.input-wrap :deep(.el-textarea__inner:focus) {
  border-color: rgba(79, 70, 229, 0.45);
  box-shadow: 0 0 0 3px rgba(79, 70, 229, 0.09);
}

.send-btn {
  height: 46px;
  padding: 0 22px;
  border-radius: 12px;
  font-weight: 700;
}

.foot-hint {
  margin-top: 7px;
  font-size: 10.5px;
  color: var(--text-light);
}

/* ---------- 右：角色 / 上下文 / Skill ---------- */
.side {
  border-left: 1px solid var(--card-border);
  background: #FCFDFF;
  overflow-y: auto;
  padding: 16px 14px 20px;
}

.side-block { margin-bottom: 20px; }

.side-title {
  display: flex;
  align-items: center;
  justify-content: space-between;
  font-size: 11px;
  font-weight: 800;
  color: var(--text-muted);
  letter-spacing: 0.05em;
  margin-bottom: 9px;
}

.side-title .muted {
  font-weight: 600;
  color: var(--text-light);
  letter-spacing: 0;
}

.role-card {
  padding: 9px 11px;
  border-radius: 11px;
  border: 1px solid var(--card-border);
  background: #fff;
  cursor: pointer;
  margin-bottom: 6px;
  transition: all 0.18s;
}

.role-card:hover { border-color: rgba(79, 70, 229, 0.3); }

.role-card.on {
  border-color: rgba(79, 70, 229, 0.5);
  background: #F5F7FF;
  box-shadow: 0 6px 16px -12px rgba(79, 70, 229, 0.6);
}

.rc-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
}

.rc-name {
  font-size: 12.5px;
  font-weight: 700;
  color: var(--text-primary);
}

.rc-check { color: var(--primary-color); font-weight: 800; font-size: 12px; }

.rc-tag {
  margin-top: 3px;
  font-size: 10.5px;
  color: var(--text-light);
}

.ctx-row {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  font-size: 11.5px;
  padding: 5px 0;
  color: var(--text-muted);
}

.ctx-row b {
  font-weight: 700;
  color: var(--text-primary);
  text-align: right;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 150px;
}

.ctx-row b.muted { color: var(--text-light); font-weight: 500; }

.ctx-btn { padding: 0; height: 22px; font-size: 11.5px; }

.sk {
  display: flex;
  align-items: flex-start;
  gap: 8px;
  padding: 7px 0;
  border-bottom: 1px dashed rgba(226, 232, 240, 0.8);
}

.sk:last-child { border-bottom: none; }

.sk-main { flex: 1; min-width: 0; }

.sk-name {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-primary);
  display: flex;
  align-items: center;
  gap: 6px;
}

.perm {
  font-size: 9.5px;
  font-weight: 700;
  padding: 0 4px;
  border-radius: 4px;
  color: #047857;
  background: #D1FAE5;
}

.perm.confirm { color: #B45309; background: #FEF3C7; }
.perm.deny { color: #B91C1C; background: #FEE2E2; }

.sk-desc {
  font-size: 10.5px;
  color: var(--text-light);
  line-height: 1.5;
  margin-top: 2px;
}

.sk-ref {
  font-size: 9.5px;
  color: var(--text-light);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  margin-top: 2px;
  opacity: 0.85;
}

.bind-tip {
  font-size: 11.5px;
  color: var(--text-muted);
  line-height: 1.65;
  background: #F8FAFC;
  border-radius: 9px;
  padding: 9px 11px;
}

@media (max-width: 1400px) {
  .insight-page { grid-template-columns: 208px minmax(0, 1fr) 258px; }
}

@media (max-width: 1180px) {
  .insight-page { grid-template-columns: 200px minmax(0, 1fr); }
  .side { display: none; }
}
</style>
