<template>
  <div class="insight-shell">
    <!-- 视图切换：队列 / 问答。两个视图共用同一个页面入口，避免值班人员记两个菜单。 -->
    <div class="view-tabs">
      <button
        class="view-tab"
        :class="{ on: view === 'triage' }"
        @click="view = 'triage'"
      >
        研判队列
        <span v-if="triagePending" class="tab-badge">{{ triagePending }}</span>
      </button>
      <button
        class="view-tab"
        :class="{ on: view === 'chat' }"
        @click="view = 'chat'"
      >
        智能问答
      </button>
    </div>

    <div v-if="view === 'triage'" class="triage-wrap">
      <TriageBoard ref="boardRef" @pending="onTriagePending" />
    </div>

  <div v-show="view === 'chat'" class="insight-page">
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
            <span class="persp-dot" :class="rolePerspective(s.agentRole)"></span>
            <span class="sess-title" :title="s.title">{{ s.title }}</span>
            <span class="sess-tools">
              <el-tooltip content="重命名" placement="top" :show-after="300">
                <span class="sess-tool" @click.stop="renameSession(s)">
                  <el-icon><EditPen /></el-icon>
                </span>
              </el-tooltip>
              <el-popconfirm
                title="删除该会话？消息会保留在审计库"
                confirm-button-text="删除"
                cancel-button-text="取消"
                width="220"
                @confirm="removeSession(s.id)"
              >
                <template #reference>
                  <span class="sess-tool del" @click.stop>
                    <el-icon><Delete /></el-icon>
                  </span>
                </template>
              </el-popconfirm>
            </span>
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

      <div class="sess-foot">
        <span>{{ sessions.length }} 个会话 · 保留 30 天</span>
      </div>
    </aside>

    <!-- ============ 中：对话区 ============ -->
    <main class="pane chat">
      <div class="chat-head">
        <div class="ch-left">
          <h3 :title="currentSession?.title || '新的分析会话'">
            {{ currentSession?.title || '新的分析会话' }}
          </h3>
          <div class="ch-sub">
            <span class="persp-badge" :class="currentRole.perspective">
              {{ currentPerspectiveName }}
            </span>
            <span class="role-badge">{{ currentRoleName }}</span>
            <span v-if="boundLabel" class="bound-badge">
              <el-icon><Link /></el-icon> {{ boundLabel }}
            </span>
            <el-tooltip :content="modeTip" placement="bottom">
              <span class="mode-badge" :class="{ hybrid: llmStatus.ready }">
                {{ llmStatus.ready ? '模型取数' : '规则模式' }}
              </span>
            </el-tooltip>
          </div>
        </div>
        <div class="ch-right">
          <el-button text size="small" @click="openBindDialog">
            <el-icon><SetUp /></el-icon> 关联对象
          </el-button>
        </div>
      </div>

      <div class="chat-body" ref="bodyRef" @scroll="onScroll">
        <!-- 欢迎态 -->
        <div v-if="!messages.length && !sending" class="welcome">
          <div class="welcome-kicker">{{ currentPerspectiveName }} · {{ currentRoleName }}</div>
          <div class="welcome-title">{{ welcomeTitle }}</div>
          <p class="welcome-sub">{{ welcomeSub }}</p>

          <div class="sugs">
            <button v-for="q in currentRole.suggestions" :key="q" class="sug" @click="send(q)">
              <span class="sug-icon"><el-icon><ArrowRight /></el-icon></span>
              <span>{{ q }}</span>
            </button>
          </div>

          <div class="welcome-grid">
            <div class="wg-item">
              <div class="wg-title">为什么有视角之分</div>
              <div class="wg-text">
                管理视角算影响面、工作量、决策项与汇报口径；运营视角给复核入口、验证方式与操作顺序。
                事实层完全共用，不会出现两套数字。
              </div>
            </div>
            <div class="wg-item">
              <div class="wg-title">回答为什么这么长</div>
              <div class="wg-text">
                每条回答固定四段：结论 · 依据 · 动作 · 执行过程。依据里写清数据来源与查询接口，可以逐条复核。
              </div>
            </div>
          </div>
        </div>

        <!-- 消息流 -->
        <template v-for="(m, i) in messages" :key="m.id">
          <div v-if="showTimeDivider(i)" class="time-divider">{{ shortTime(m.createdAt) }}</div>

          <div class="msg" :class="m.role">
            <template v-if="m.role === 'user'">
              <div class="bubble-user">{{ m.content }}</div>
            </template>

            <template v-else>
              <div class="answer">
                <div class="ans-head">
                  <span class="ans-avatar" :class="rolePerspective(m.agentRole)">
                    {{ roleName(m.agentRole).slice(0, 2) }}
                  </span>
                  <span class="ans-role">{{ roleName(m.agentRole) }}</span>
                  <span class="conf" :class="confClass(m.confidence)" :title="'置信度 ' + (m.confidence ?? 0) + '%'">
                    置信 {{ m.confidence ?? 0 }}%
                  </span>
                  <span class="tag-intent">{{ intentLabel(m.intent) }}</span>
                  <span class="ans-dur">{{ m.durationMs ?? 0 }} ms</span>
                  <span
                    v-if="(m.mode === 'hybrid' || m.mode === 'agent') && m.llmModel"
                    class="ans-llm"
                    :title="m.mode === 'agent'
                      ? '取数与结论由 ' + m.llmModel + ' 在只读工具白名单内完成，答案中的数字经二次校验'
                      : '措辞由 ' + m.llmModel + ' 改写；事实、数字与结论来自只读查询与规则引擎'"
                  >
                    <el-icon><MagicStick /></el-icon>{{ m.llmModel }}
                  </span>
                  <span class="ans-tools">
                    <el-tooltip content="复制回答" placement="top" :show-after="300">
                      <span class="ans-tool" @click="copyMessage(m)">
                        <el-icon><DocumentCopy /></el-icon>
                      </span>
                    </el-tooltip>
                  </span>
                </div>

                <div class="ans-conclusion">{{ m.content }}</div>
                <div v-if="m.llmFallback" class="llm-fallback">
                  <el-icon><WarningFilled /></el-icon>
                  <span>本次模型未参与，已用确定性链路回答：{{ m.llmFallback }}</span>
                </div>
                <div class="ans-body" v-html="mdToHtml(m.answer || '')"></div>

                <!-- 依据 -->
                <details class="ev-block" v-if="m.evidence && m.evidence.length" :open="m.evidence.length <= 3">
                  <summary>
                    依据 · {{ m.evidence.length }} 条
                    <span class="sum-hint">数据来源与查询接口可逐条复核</span>
                  </summary>
                  <div class="ev" v-for="(e, ei) in m.evidence" :key="ei" :class="e.status">
                    <span class="ev-dot"></span>
                    <div class="ev-main">
                      <div class="ev-title">
                        {{ e.title }}
                        <span class="ev-src">{{ e.source }} · {{ e.queryRef }}</span>
                      </div>
                      <div class="ev-detail">{{ e.detail }}</div>
                    </div>
                    <span class="ev-hits" v-if="e.hits > 0">{{ e.hits }}</span>
                  </div>
                </details>

                <!-- 动作 -->
                <div class="act-block" v-if="m.actions && m.actions.length">
                  <div class="block-title">待确认动作</div>
                  <div class="acts">
                    <button v-for="a in m.actions" :key="a.id" class="act" @click="confirmAction(a)">
                      <span class="act-label">{{ a.label }}</span>
                      <span class="act-risk" :class="a.risk">{{ a.risk }}风险</span>
                    </button>
                  </div>
                </div>

                <!-- 取数轨迹 -->
                <details class="steps" v-if="m.steps && m.steps.length">
                  <summary>
                    {{ m.mode === 'agent' ? '取数轨迹' : '执行过程' }} · {{ m.steps.length }} 步
                    <span class="sum-hint">{{ m.mode === 'agent' ? '模型自主取数，逐步可复核' : '全部为预置只读查询' }}</span>
                  </summary>
                  <div class="step" v-for="st in m.steps" :key="st.seq">
                    <span class="step-seq">{{ st.seq }}</span>
                    <span class="step-label">{{ st.label }}</span>
                    <code class="step-ref">{{ st.queryRef }}</code>
                    <span class="step-status" :class="st.status">{{ stepText(st.status) }}</span>
                    <span class="step-cost">{{ st.costMs }}ms</span>
                  </div>
                </details>

                <!-- 追问建议（仅最后一条） -->
                <div class="fu-block" v-if="i === messages.length - 1 && m.followUps && m.followUps.length">
                  <span class="fu-label">继续问</span>
                  <button v-for="q in m.followUps" :key="q" class="fu" @click="send(q)">{{ q }}</button>
                </div>
              </div>
            </template>
          </div>
        </template>

        <!-- 生成中 -->
        <div v-if="sending" class="msg assistant">
          <div class="answer thinking">
            <span class="pulse"></span>
            <div class="think-main">
              <div class="think-title">{{ thinkingText }}</div>
              <div class="think-sub">已用时 {{ elapsed }}s · 全部为只读查询，不产生任何变更</div>
            </div>
          </div>
        </div>

        <!-- 失败态：给出去向，不留白屏 -->
        <div v-if="errorText" class="err-card">
          <div class="err-title">这一轮没答上来</div>
          <div class="err-text">{{ errorText }}</div>
          <div class="err-acts">
            <el-button size="small" @click="retry">重试</el-button>
            <el-button size="small" text @click="errorText = ''">忽略</el-button>
          </div>
        </div>
      </div>

      <transition name="fade">
        <div v-if="!atBottom && messages.length" class="fab" @click="scrollBottom(true)">
          <el-icon><ArrowDown /></el-icon>
        </div>
      </transition>

      <!-- 输入区 -->
      <div class="chat-foot">
        <div class="ctx-chips" v-if="boundLabel || enabledSkills.length">
          <span v-if="boundLabel" class="chip bound">
            <el-icon><Link /></el-icon>{{ boundLabel }}
            <span class="chip-x" title="解除绑定" @click.stop="clearBound">×</span>
          </span>
          <span class="chip" v-for="sk in enabledSkills" :key="sk.id">
            {{ sk.name }}
          </span>
        </div>
        <div class="input-box" :class="{ focus: inputFocus }">
          <el-input
            v-model="draft"
            type="textarea"
            :autosize="{ minRows: 1, maxRows: 6 }"
            resize="none"
            :placeholder="inputPlaceholder"
            @focus="inputFocus = true"
            @blur="inputFocus = false"
            @keydown.enter.exact.prevent="onEnter"
          />
          <div class="input-actions">
            <span class="input-hint">Enter 发送 · Shift + Enter 换行</span>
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
        </div>
        <div class="foot-hint">
          结论由现网只读查询装配，置信度低于 60% 请人工复核；处置动作仅提方案，执行需人工确认。
        </div>
      </div>
    </main>

    <!-- ============ 右：视角 / 角色 / 上下文 ============ -->
    <aside class="pane side">
      <div class="side-block">
        <div class="side-title">选择视角</div>
        <div class="persp-switch">
          <button
            v-for="p in perspectives"
            :key="p.id"
            class="persp-btn"
            :class="{ on: p.id === perspective }"
            @click="switchPerspective(p.id)"
          >
            <span class="pb-name">{{ p.name }}</span>
            <span class="pb-aud">{{ p.audience }}</span>
          </button>
        </div>
        <div class="persp-desc">{{ currentPerspectiveVo?.desc }}</div>
      </div>

      <div class="side-block">
        <div class="side-title">
          智能体
          <span class="muted">{{ perspectiveRoles.length }} 个</span>
        </div>
        <div
          v-for="r in perspectiveRoles"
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

        <div class="role-detail">
          <div class="rd-row">
            <span class="rd-k">给谁看</span>
            <span class="rd-v">{{ currentRole.audience }}</span>
          </div>
          <div class="rd-row">
            <span class="rd-k">回答什么</span>
            <span class="rd-v">{{ currentRole.scope }}</span>
          </div>
          <div class="rd-row">
            <span class="rd-k">不回答</span>
            <span class="rd-v muted">{{ currentRole.forbidden }}</span>
          </div>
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
        <div class="ctx-row">
          <span>多轮记忆</span>
          <b class="muted">沿用上一轮意图</b>
        </div>
        <el-button text size="small" class="ctx-btn" @click="openBindDialog">
          更换关联对象
        </el-button>
      </div>

      <details class="side-block sk-fold">
        <summary class="side-title">
          查询能力（Skill）
          <span class="muted">{{ enabledSkills.length }} / {{ skills.length }} 启用 · 只读</span>
        </summary>
        <div class="sk" v-for="sk in skills" :key="sk.id">
          <div class="sk-main">
            <div class="sk-name">
              {{ sk.name }}
              <span class="perm" :class="sk.permission">{{ permText(sk.permission) }}</span>
            </div>
            <div class="sk-ref">{{ sk.queryRef }}</div>
          </div>
          <el-switch
            :model-value="sk.enabled"
            size="small"
            @change="(v: any) => switchSkill(sk, !!v)"
          />
        </div>
        <div class="sk-tip">本轮仅启用只读查询，扩展 Skill 注册在下一阶段接入。</div>
      </details>
    </aside>

    <!-- 关联对象对话框 -->
    <el-dialog v-model="bindVisible" title="关联对象" width="520px" class="elite-dialog" append-to-body>
      <div class="bind-tip">
        绑定后回答会针对该对象取数；未绑定时只做全网聚合，并明确说明「无法出具单机结论」。
      </div>
      <el-form label-position="top" class="elite-form" style="margin-top: 12px">
        <el-form-item label="对象类型">
          <el-radio-group v-model="bindForm.type">
            <el-radio-button value="AGENT">终端</el-radio-button>
            <el-radio-button value="">不绑定（全网口径）</el-radio-button>
          </el-radio-group>
        </el-form-item>

        <template v-if="bindForm.type === 'AGENT'">
          <el-form-item label="选择终端">
            <el-select
              v-model="bindForm.id"
              filterable
              remote
              clearable
              reserve-keyword
              placeholder="输入主机名或 IP 搜索"
              :remote-method="searchTargets"
              :loading="targetLoading"
              style="width: 100%"
              @change="onTargetChange"
            >
              <el-option
                v-for="t in targetOptions"
                :key="t.agentId"
                :label="`${t.hostname || t.agentId} · ${t.ipAddress || '—'}`"
                :value="t.agentId"
              >
                <div class="tgt-opt">
                  <span class="tgt-name">{{ t.hostname || t.agentId }}</span>
                  <span class="tgt-meta">{{ t.ipAddress || '—' }} · {{ t.osType }} {{ t.osVersion }}</span>
                  <span class="tgt-status" :class="t.status === 'ONLINE' ? 'on' : 'off'">
                    {{ t.status === 'ONLINE' ? '在线' : '离线' }}
                  </span>
                </div>
              </el-option>
            </el-select>
          </el-form-item>
          <el-form-item label="显示名称（可选）">
            <el-input v-model="bindForm.label" placeholder="例如 研发-张三-PC" />
          </el-form-item>
        </template>
      </el-form>
      <template #footer>
        <el-button @click="bindVisible = false">取消</el-button>
        <el-button type="primary" @click="applyBind">确定</el-button>
      </template>
    </el-dialog>
  </div>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onMounted, onUnmounted, ref, watch } from 'vue'
import { ElMessageBox } from 'element-plus'
import { notify } from '@/components/feedback/toastStore'
import {
  Plus, Search, Link, SetUp, EditPen, Delete, DocumentCopy, ArrowDown, ArrowRight,
  MagicStick, WarningFilled
} from '@element-plus/icons-vue'
import {
  listSessions, createSession, getSession, updateSession, deleteSession, ask,
  getAgents, getPerspectives, getSkills, toggleSkill, getTargets
} from '@/api/insight'
import { getLlmStatus } from '@/api/llm'
import TriageBoard from './TriageBoard.vue'
import type {
  AgentRoleVo, PerspectiveVo, ChatSession, MessageView, SkillVo, ActionItem, TargetVo
} from '@/api/insight'

const LS_PERSPECTIVE = 'xdr.insight.perspective'
const LS_VIEW = 'xdr.insight.view'

/** 视图：triage（研判队列）/ chat（智能问答） */
const view = ref<'triage' | 'chat'>((localStorage.getItem(LS_VIEW) as any) || 'triage')
const triagePending = ref(0)
const boardRef = ref<any>(null)

function onTriagePending(n: number) {
  triagePending.value = n
}

watch(view, (v) => {
  localStorage.setItem(LS_VIEW, v)
})

const sessions = ref<ChatSession[]>([])
const messages = ref<MessageView[]>([])
const roles = ref<AgentRoleVo[]>([])
const perspectives = ref<PerspectiveVo[]>([])
const skills = ref<SkillVo[]>([])

const perspective = ref(localStorage.getItem(LS_PERSPECTIVE) || 'ops')
const currentId = ref('')
const currentSession = ref<ChatSession | null>(null)
const currentRoleId = ref('')
const keyword = ref('')
const draft = ref('')
const sending = ref(false)
const elapsed = ref(0)
const thinkingText = ref('正在执行预置只读查询…')
const errorText = ref('')
const lastQuestion = ref('')
const loadingSessions = ref(false)
const atBottom = ref(true)
const inputFocus = ref(false)
const bodyRef = ref<HTMLElement | null>(null)

const bindVisible = ref(false)
const bindForm = ref<{ type: string; id: string; label: string }>({ type: '', id: '', label: '' })
const targetOptions = ref<TargetVo[]>([])
const targetLoading = ref(false)

const defaultRole: AgentRoleVo = {
  id: 'threat', name: '威胁分析专家', perspective: 'ops', audience: '', tagline: '',
  scope: '', forbidden: '', skills: [], suggestions: []
}

const perspectiveRoles = computed(() => roles.value.filter(r => r.perspective === perspective.value))
const currentPerspectiveVo = computed(() => perspectives.value.find(p => p.id === perspective.value))
const currentPerspectiveName = computed(() => currentPerspectiveVo.value?.name || (perspective.value === 'manage' ? '管理视角' : '运营视角'))
const currentRole = computed(() =>
  perspectiveRoles.value.find(r => r.id === currentRoleId.value)
  || roles.value.find(r => r.id === currentRoleId.value)
  || defaultRole
)
const currentRoleName = computed(() => currentRole.value.name)
const enabledSkills = computed(() => skills.value.filter(s => s.enabled))
const boundLabel = computed(() => {
  const s = currentSession.value
  if (!s || !s.boundId) return ''
  return s.boundLabel || s.boundId
})
/** 模型状态只决定徽标与提示文案；取不到时按规则模式展示，不影响问答 */
const llmStatus = ref<{ enabled: boolean; ready: boolean; mode: string; model: string; scope: string }>({
  enabled: false,
  ready: false,
  mode: 'rule',
  model: '',
  scope: '',
})

const modeTip = computed(() => {
  if (llmStatus.value.ready) {
    const model = llmStatus.value.model || '已配置'
    return `模型取数（${model}）：模型在只读工具白名单内自主决定查哪些数据，`
      + `结论只允许引用取数结果、数字会被二次校验；超时或输出不合格会自动回退规则引擎并在回答里标明`
  }
  return '当前为规则模式：意图识别、取数、装配全部是确定性代码，模型只负责措辞；可在「系统 → 大模型配置」接入模型'
})

const welcomeTitle = computed(() => perspective.value === 'manage'
  ? '今天想先看哪个数？'
  : '从哪开始排查？')
const inputPlaceholder = computed(() => perspective.value === 'manage'
  ? '从管理视角提问，例如：本周风险是升还是降'
  : '从运营视角提问，例如：这台终端最近有没有可疑外联')
const welcomeSub = computed(() => perspective.value === 'manage'
  ? '我不做自由聊天。每条回答固定给出「结论 · 依据 · 动作」，并算清影响面、工作量与决策项。'
  : '我不做自由聊天。每条回答固定给出「结论 · 依据 · 动作」，并写清复核入口与操作顺序。')

const roleMap: Record<string, string> = {
  overview: '运营总览', governance: '安全治理', threat: '威胁分析', response: '应急处置', compliance: '基线合规'
}
const intentMap: Record<string, string> = {
  OVERVIEW: '整体态势', ASSET: '资产盘查', INTRUSION: '失陷研判',
  RESPONSE: '处置编排', BASELINE: '基线偏差', COMPLIANCE: '合规缺口',
  POLICY: '策略生效', UNKNOWN: '通用咨询'
}

function roleName(id?: string) { return id ? (roleMap[id] || id) : '—' }
function rolePerspective(id?: string) {
  const r = roles.value.find(x => x.id === id)
  return r ? r.perspective : 'ops'
}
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

/** 相邻两条消息间隔超过 5 分钟才插时间条，避免满屏时间 */
function showTimeDivider(i: number) {
  if (i === 0) return true
  const prev = messages.value[i - 1]?.createdAt
  const cur = messages.value[i]?.createdAt
  if (!prev || !cur) return false
  const a = new Date(prev.replace(' ', 'T')).getTime()
  const b = new Date(cur.replace(' ', 'T')).getTime()
  if (Number.isNaN(a) || Number.isNaN(b)) return false
  return b - a > 5 * 60 * 1000
}

/** 轻量渲染：加粗、行内代码、有序/无序列表、段落。不引入 markdown 库，也不允许 HTML 透传 */
function mdToHtml(text: string) {
  if (!text) return ''
  const esc = text.replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
  const inline = (s: string) => s
    .replace(/\*\*(.+?)\*\*/g, '<strong>$1</strong>')
    .replace(/`([^`]+)`/g, '<code>$1</code>')

  const lines = esc.split('\n')
  const out: string[] = []
  let list: 'ul' | 'ol' | null = null
  const closeList = () => {
    if (list) { out.push(`</${list}>`); list = null }
  }

  for (const raw of lines) {
    const line = raw.replace(/\s+$/, '')
    const ol = line.match(/^\s*(\d+)\.\s+(.*)$/)
    const ul = line.match(/^\s*[-*·]\s+(.*)$/)
    if (ol) {
      if (list !== 'ol') { closeList(); out.push('<ol>'); list = 'ol' }
      out.push(`<li>${inline(ol[2] ?? '')}</li>`)
    } else if (ul) {
      if (list !== 'ul') { closeList(); out.push('<ul>'); list = 'ul' }
      out.push(`<li>${inline(ul[1] ?? '')}</li>`)
    } else if (!line.trim()) {
      closeList()
    } else {
      closeList()
      out.push(`<p>${inline(line)}</p>`)
    }
  }
  closeList()
  return out.join('')
}

function scrollBottom(force = false) {
  nextTick(() => {
    const el = bodyRef.value
    if (!el) return
    if (force || atBottom.value) {
      el.scrollTop = el.scrollHeight
      atBottom.value = true
    }
  })
}

/** 新回答落地时的滚动策略：长答案对齐到卡片顶部（先看到结论），短答案贴底 */
function scrollToLastAnswer() {
  nextTick(() => {
    const el = bodyRef.value
    if (!el) return
    const cards = el.querySelectorAll('.msg.assistant .answer')
    const last = cards[cards.length - 1] as HTMLElement | undefined
    if (!last) {
      el.scrollTop = el.scrollHeight
      return
    }
    const cardH = last.getBoundingClientRect().height
    if (cardH > el.clientHeight * 0.85) {
      el.scrollTop = last.offsetTop - el.offsetTop - 6
      atBottom.value = false
    } else {
      el.scrollTop = el.scrollHeight
      atBottom.value = true
    }
  })
}

function onScroll() {
  const el = bodyRef.value
  if (!el) return
  atBottom.value = el.scrollHeight - el.scrollTop - el.clientHeight < 40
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

async function loadCatalog() {
  try {
    const [p, a, s]: any[] = await Promise.all([getPerspectives(), getAgents(), getSkills()])
    perspectives.value = p?.data || []
    roles.value = a?.data || []
    skills.value = s?.data || []
    // 视角兜底：接口没返回时用角色自带的 perspective 反推
    if (!perspectives.value.length && roles.value.length) {
      perspectives.value = [
        { id: 'manage', name: '管理视角', audience: '领导 / 安全负责人', desc: '', roles: [] },
        { id: 'ops', name: '运营视角', audience: '安全运营 / 值班与运维', desc: '', roles: [] }
      ]
    }
    const allowed = roles.value.some(r => r.perspective === perspective.value)
    if (!allowed) perspective.value = roles.value[0]?.perspective || 'ops'
    if (!currentRoleId.value || !roles.value.some(r => r.id === currentRoleId.value)) {
      currentRoleId.value = perspectiveRoles.value[0]?.id || roles.value[0]?.id || 'threat'
    }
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
  errorText.value = ''
  const resp: any = await getSession(id)
  const data = resp?.data || {}
  currentSession.value = data.session || null
  messages.value = data.messages || []
  if (data.session?.agentRole) {
    currentRoleId.value = data.session.agentRole
    const r = roles.value.find(x => x.id === data.session.agentRole)
    if (r) perspective.value = r.perspective
  }
  atBottom.value = true
  scrollBottom(true)
}

function startNewSession() {
  if (sending.value) return
  currentId.value = ''
  currentSession.value = null
  messages.value = []
  draft.value = ''
  errorText.value = ''
  currentRoleId.value = perspectiveRoles.value[0]?.id || currentRoleId.value
}

async function removeSession(id: string) {
  await deleteSession(id)
  notify.success('会话已删除')
  if (currentId.value === id) startNewSession()
  await loadSessions()
}

async function renameSession(s: ChatSession) {
  try {
    const res: any = await ElMessageBox.prompt('给这个会话起个能找回的名字', '重命名会话', {
      inputValue: s.title,
      confirmButtonText: '保存',
      cancelButtonText: '取消',
      inputValidator: (v: string) => (v && v.trim() ? true : '标题不能为空')
    })
    const nextTitle = String(res?.value ?? '').trim()
    if (!nextTitle) return
    const resp: any = await updateSession(s.id, { title: nextTitle })
    s.title = resp?.data?.title || nextTitle
    if (currentSession.value?.id === s.id) currentSession.value = resp?.data || currentSession.value
    notify.success('已重命名')
  } catch { /* 取消 */ }
}

// ---------------- 发送 ----------------

async function ensureSession(): Promise<string> {
  if (currentId.value) return currentId.value
  const payload: Record<string, any> = { agentRole: currentRoleId.value }
  if (bindForm.value.type && bindForm.value.id) {
    payload.boundType = bindForm.value.type
    payload.boundId = bindForm.value.id
    payload.boundLabel = bindForm.value.label || bindForm.value.id
  }
  const resp: any = await createSession(payload)
  const s = resp?.data as ChatSession
  currentId.value = s.id
  currentSession.value = s
  await loadSessions()
  return s.id
}

let timer: any = null
const THINKING_STEPS = [
  '正在执行预置只读查询…',
  '正在装配依据与执行过程…',
  '正在按当前视角组织结论…'
] as const

async function send(text?: string) {
  const content = (text ?? draft.value).trim()
  if (!content || sending.value) return
  sending.value = true
  errorText.value = ''
  lastQuestion.value = content
  draft.value = ''
  atBottom.value = true

  const tmpId = 'tmp-u-' + Date.now()
  messages.value.push({ id: tmpId, role: 'user', content } as MessageView)
  scrollBottom(true)

  elapsed.value = 0
  thinkingText.value = THINKING_STEPS[0]
  timer = setInterval(() => {
    elapsed.value += 1
    if (elapsed.value === 3) thinkingText.value = THINKING_STEPS[1]
    if (elapsed.value === 6) thinkingText.value = THINKING_STEPS[2]
  }, 1000)

  try {
    const sid = await ensureSession()
    const resp: any = await ask(sid, { content, role: currentRoleId.value })
    const data = resp?.data || {}
    const idx = messages.value.findIndex(m => m.id === tmpId)
    if (idx >= 0) {
      if (data.userMessage) messages.value.splice(idx, 1, data.userMessage)
      else messages.value.splice(idx, 1)
    }
    if (data.message) messages.value.push(data.message)
    if (data.session) currentSession.value = data.session
    await loadSessions()
    scrollToLastAnswer()
  } catch (e: any) {
    // 保留用户提问，再把失败原因说清楚：不要让界面只剩自己那句话
    errorText.value = e?.message
      ? `请求未完成：${e.message}`
      : '请求未完成（服务无响应或超时）。请确认后端 8008 已启动，或点重试。'
  } finally {
    clearInterval(timer)
    timer = null
    sending.value = false
  }
}

function retry() {
  const q = lastQuestion.value
  errorText.value = ''
  if (q) send(q)
}

function onEnter() {
  send()
}

async function copyMessage(m: MessageView) {
  const text = [m.content, m.answer || ''].filter(Boolean).join('\n\n')
  try {
    await navigator.clipboard.writeText(text)
    notify.success('已复制这条回答', undefined, 'copy-answer')
  } catch {
    notify.warning('浏览器拒绝了剪贴板访问', '可手动选中文字复制', 'copy-answer')
  }
}

// ---------------- 视角 / 角色 / Skill / 绑定 ----------------

async function switchPerspective(id: string) {
  if (id === perspective.value) return
  perspective.value = id
  localStorage.setItem(LS_PERSPECTIVE, id)
  const first = perspectiveRoles.value[0]
  if (first) await switchRole(first.id, true)
  notify.success(`已切换到「${currentPerspectiveVo.value?.name || id}」`, undefined, 'switch-scope')
}

async function switchRole(id: string, silent = false) {
  currentRoleId.value = id
  if (currentId.value) {
    try {
      const resp: any = await updateSession(currentId.value, { agentRole: id })
      currentSession.value = resp?.data || currentSession.value
    } catch { /* 拦截器已提示 */ }
  }
  if (!silent) notify.success(`已切换到「${roleName(id)}」`, '会话上下文保留', 'switch-scope')
}

async function switchSkill(sk: SkillVo, enabled: boolean) {
  try {
    await toggleSkill(sk.id, enabled)
    sk.enabled = enabled
    notify.success(`已${enabled ? '启用' : '关闭'} Skill「${sk.name}」`, undefined, 'toggle-skill')
  } catch { /* 拦截器已提示 */ }
}

async function openBindDialog() {
  const s = currentSession.value
  bindForm.value = { type: s?.boundId ? (s.boundType || 'AGENT') : 'AGENT', id: s?.boundId || '', label: s?.boundLabel || '' }
  bindVisible.value = true
  if (!targetOptions.value.length) await searchTargets('')
}

async function searchTargets(q: string) {
  targetLoading.value = true
  try {
    const resp: any = await getTargets(q)
    targetOptions.value = resp?.data || []
  } catch {
    targetOptions.value = []
  } finally {
    targetLoading.value = false
  }
}

function onTargetChange(v: string) {
  const t = targetOptions.value.find(x => x.agentId === v)
  if (t) bindForm.value.label = t.hostname || v
}

async function applyBind() {
  const f = bindForm.value
  if (f.type && !f.id) {
    notify.warning('请先选择一台终端')
    return
  }
  if (!currentId.value) {
    bindVisible.value = false
    notify.success(f.type ? '已记录关联对象，创建会话时生效' : '已取消绑定')
    return
  }
  const resp: any = await updateSession(currentId.value, {
    boundType: f.type,
    boundId: f.type ? f.id : null,
    boundLabel: f.type ? (f.label || f.id) : null
  })
  currentSession.value = resp?.data || currentSession.value
  bindVisible.value = false
  notify.success(f.type ? '已关联对象，下一次提问将按该对象取数' : '已解除绑定')
}

async function clearBound() {
  if (!currentId.value) {
    bindForm.value = { type: '', id: '', label: '' }
    return
  }
  const resp: any = await updateSession(currentId.value, { boundType: '', boundId: null, boundLabel: null })
  currentSession.value = resp?.data || currentSession.value
  notify.success('已解除绑定')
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

onMounted(async () => {
  loadLlmStatus()
  await loadCatalog()
  await loadSessions()
  const first: ChatSession | undefined = sessions.value[0]
  if (first) await openSession(first.id)
})

async function loadLlmStatus() {
  try {
    llmStatus.value = await getLlmStatus()
  } catch {
    // 拿不到就按规则模式显示，问答本身不依赖这个状态
  }
}

onUnmounted(() => {
  if (timer) clearInterval(timer)
})
</script>

<style scoped>
/* 外层容器：Tab 在上，内容区在下。高度必须撑满，否则内部的 100% 高度会塌成 0 */
.insight-shell {
  display: flex;
  flex-direction: column;
  height: 100%;
  max-height: 100%;
  min-height: 0;
  background: var(--bg-color);
}

.view-tabs {
  display: flex;
  align-items: center;
  gap: 4px;
  padding: 0 18px;
  flex-shrink: 0;
  background: #fff;
  border-bottom: 1px solid var(--card-border);
}

.view-tab {
  position: relative;
  appearance: none;
  border: none;
  background: transparent;
  padding: 12px 14px 11px;
  font-size: 13px;
  font-weight: 600;
  color: var(--text-muted);
  cursor: pointer;
  border-bottom: 2px solid transparent;
  transition: color 0.15s, border-color 0.15s;
  display: inline-flex;
  align-items: center;
  gap: 6px;
}

.view-tab:hover {
  color: var(--text-secondary);
}

.view-tab.on {
  color: var(--tone-indigo);
  border-bottom-color: var(--tone-indigo);
}

.view-tab:focus-visible {
  outline: 2px solid var(--tone-indigo);
  outline-offset: -2px;
}

.tab-badge {
  font-size: 10.5px;
  font-weight: 700;
  line-height: 1;
  padding: 3px 6px;
  border-radius: 999px;
  background: var(--tone-amber-soft);
  color: var(--tone-amber);
  border: 1px solid var(--tone-amber-line);
}

/* 队列视图占满整宽：研判卡片需要横向空间放分数、结论、置信度和展开区 */
.triage-wrap {
  flex: 1;
  min-height: 0;
  overflow: hidden;
  padding: 14px;
  box-sizing: border-box;
}

.triage-wrap > * {
  height: 100%;
  background: #fff;
  border: 1px solid var(--card-border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-soft);
}

.insight-page {
  display: grid;
  grid-template-columns: 264px minmax(0, 1fr) 320px;
  /* 用百分比而不是 calc(100vh - 64px)：顶部导航实际占 64px + 1px 边框，
     calc 会多出 1px 溢出，外层内容区就冒出滚动条并把三栏挤压。 */
  height: 100%;
  max-height: 100%;
  background: var(--bg-color);
  gap: 14px;
  padding: 14px;
  box-sizing: border-box;
}

.pane {
  background: #fff;
  display: flex;
  flex-direction: column;
  min-height: 0;
  border: 1px solid var(--card-border);
  border-radius: var(--radius-lg);
  box-shadow: var(--shadow-soft);
  overflow: hidden;
}

/* ---------- 左：会话列表 ---------- */
.sessions {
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

.sess-item:hover { background: #F1F5F9; }

.sess-item.on {
  background: #EEF2FF;
  box-shadow: inset 3px 0 0 var(--primary-color);
}

.sess-top {
  display: flex;
  align-items: center;
  gap: 6px;
}

.persp-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex-shrink: 0;
  background: #0EA5E9;
}

.persp-dot.manage { background: #7C3AED; }

.sess-title {
  flex: 1;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.sess-tools {
  display: flex;
  gap: 2px;
  opacity: 0;
  transition: opacity 0.15s;
}

.sess-item:hover .sess-tools { opacity: 1; }

.sess-tool {
  font-size: 12px;
  color: var(--text-light);
  padding: 1px 2px;
  line-height: 1;
  display: flex;
}

.sess-tool:hover { color: var(--primary-color); }
.sess-tool.del:hover { color: #EF4444; }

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

.sess-empty .hint { margin-top: 4px; font-size: 11px; }

.sess-foot {
  border-top: 1px solid var(--card-border);
  padding: 8px 14px;
  font-size: 10.5px;
  color: var(--text-light);
}

/* ---------- 中：对话区 ---------- */
.chat {
  background: #fff;
  position: relative;
}

.chat-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  padding: 14px 22px;
  border-bottom: 1px solid var(--card-border);
  gap: 12px;
}

.ch-left { min-width: 0; }

.ch-left h3 {
  margin: 0;
  font-size: 15px;
  font-weight: 800;
  color: var(--text-primary);
  letter-spacing: -0.01em;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 520px;
}

.ch-sub {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-top: 6px;
  flex-wrap: wrap;
}

.persp-badge {
  font-size: 11px;
  font-weight: 700;
  padding: 2px 8px;
  border-radius: 6px;
  color: #0369A1;
  background: #E0F2FE;
}

.persp-badge.manage { color: #6D28D9; background: #F3E8FF; }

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
  max-width: 260px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.mode-badge {
  font-size: 11px;
  color: #B45309;
  background: #FEF3C7;
  padding: 2px 8px;
  border-radius: 6px;
  cursor: help;
}

/* 接入模型后不再是「只有规则」，用靛蓝区分，避免和「需人工复核」的琥珀色混淆 */
.mode-badge.hybrid {
  color: #4338CA;
  background: #EEF2FF;
}

.chat-body {
  flex: 1;
  overflow-y: auto;
  padding: 20px 22px 8px;
  min-height: 0;
}

/* 欢迎态 */
.welcome {
  max-width: 680px;
  margin: 6vh auto 0;
}

.welcome-kicker {
  display: inline-block;
  font-size: 11px;
  font-weight: 700;
  color: var(--primary-color);
  background: rgba(79, 70, 229, 0.07);
  padding: 3px 9px;
  border-radius: 6px;
  margin-bottom: 12px;
}

.welcome-title {
  font-size: 25px;
  font-weight: 800;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.welcome-sub {
  margin: 10px 0 18px;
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
  display: flex;
  align-items: center;
  gap: 9px;
  text-align: left;
  padding: 11px 13px;
  border-radius: 12px;
  border: 1px solid var(--card-border);
  background: #fff;
  font-size: 12.5px;
  color: var(--text-secondary);
  cursor: pointer;
  transition: all 0.18s;
}

.sug-icon {
  display: flex;
  color: var(--primary-color);
  opacity: 0.5;
  transition: all 0.18s;
}

.sug:hover {
  border-color: rgba(79, 70, 229, 0.35);
  background: #FAFBFF;
  color: var(--text-primary);
  transform: translateX(2px);
}

.sug:hover .sug-icon { opacity: 1; transform: translateX(2px); }

.welcome-grid {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 10px;
  margin-top: 22px;
}

.wg-item {
  border: 1px dashed var(--card-border);
  border-radius: 12px;
  padding: 11px 13px;
  background: #FCFDFF;
}

.wg-title {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 5px;
}

.wg-text {
  font-size: 11px;
  line-height: 1.7;
  color: var(--text-light);
}

/* 消息 */
.time-divider {
  text-align: center;
  font-size: 10.5px;
  color: var(--text-light);
  margin: 4px 0 14px;
}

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
  padding: 13px 15px 14px;
  background: #fff;
  box-shadow: 0 6px 20px -14px rgba(15, 23, 42, 0.16);
}

.answer.thinking {
  display: flex;
  align-items: flex-start;
  gap: 10px;
  font-size: 12.5px;
  color: var(--text-muted);
}

.think-title { font-weight: 700; color: var(--text-secondary); }
.think-sub { margin-top: 3px; font-size: 11px; color: var(--text-light); }

.pulse {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-top: 5px;
  flex-shrink: 0;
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

.ans-avatar {
  width: 24px;
  height: 24px;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 10px;
  font-weight: 800;
  color: #0369A1;
  background: #E0F2FE;
  flex-shrink: 0;
}

.ans-avatar.manage { color: #6D28D9; background: #F3E8FF; }

.ans-role {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-primary);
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

.tag-intent {
  font-size: 11px;
  color: var(--text-muted);
  background: #F8FAFC;
  border: 1px solid var(--card-border);
  padding: 2px 7px;
  border-radius: 6px;
}

.ans-dur {
  font-size: 10.5px;
  color: var(--text-light);
  font-variant-numeric: tabular-nums;
}

.ans-tools { margin-left: auto; display: flex; gap: 4px; opacity: 0; transition: opacity 0.15s; }
.answer:hover .ans-tools { opacity: 1; }

.ans-tool {
  display: flex;
  cursor: pointer;
  color: var(--text-light);
  font-size: 13px;
}

.ans-tool:hover { color: var(--primary-color); }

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

/* 单条回答上的模型署名：显示"谁改的"，一眼能分出规则回答与模型回答 */
.ans-llm {
  display: inline-flex;
  align-items: center;
  gap: 3px;
  font-size: 10.5px;
  color: #4338CA;
  background: #EEF2FF;
  padding: 1px 7px;
  border-radius: 5px;
  cursor: help;
  max-width: 180px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.llm-fallback {
  display: flex;
  align-items: flex-start;
  gap: 6px;
  margin: 0 0 10px;
  padding: 8px 10px;
  border-radius: 8px;
  background: rgba(245, 158, 11, 0.08);
  border: 1px solid rgba(245, 158, 11, 0.22);
  color: #92400E;
  font-size: 11.5px;
  line-height: 1.65;
}

.ans-body :deep(p) { margin: 0 0 8px; }
.ans-body :deep(p:last-child) { margin-bottom: 0; }
.ans-body :deep(strong) { color: var(--text-primary); font-weight: 700; }
.ans-body :deep(code) {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  background: #F1F5F9;
  padding: 1px 5px;
  border-radius: 4px;
  color: #B45309;
}
.ans-body :deep(ul), .ans-body :deep(ol) {
  margin: 0 0 9px;
  padding-left: 19px;
}
.ans-body :deep(li) { margin: 2px 0; }

/* 追问 */
.fu-block {
  display: flex;
  align-items: center;
  gap: 6px;
  flex-wrap: wrap;
  margin-top: 12px;
  padding-top: 10px;
  border-top: 1px dashed var(--card-border);
}

.fu-label {
  font-size: 10.5px;
  font-weight: 700;
  color: var(--text-light);
}

.fu {
  font-size: 11.5px;
  color: var(--primary-color);
  background: rgba(79, 70, 229, 0.06);
  border: 1px solid rgba(79, 70, 229, 0.18);
  border-radius: 20px;
  padding: 4px 10px;
  cursor: pointer;
  transition: all 0.16s;
}

.fu:hover {
  background: rgba(79, 70, 229, 0.12);
  border-color: rgba(79, 70, 229, 0.35);
}

/* 依据 / 执行过程 */
.ev-block, .steps, .act-block { margin-top: 12px; }

.ev-block, .steps {
  border: 1px solid var(--card-border);
  border-radius: 10px;
  padding: 8px 11px;
  background: #FCFDFF;
}

.ev-block > summary, .steps > summary {
  cursor: pointer;
  font-size: 11.5px;
  font-weight: 700;
  color: var(--text-secondary);
  list-style: none;
  display: flex;
  align-items: center;
  gap: 8px;
}

.ev-block > summary::-webkit-details-marker,
.steps > summary::-webkit-details-marker { display: none; }

.sum-hint {
  font-weight: 400;
  color: var(--text-light);
  font-size: 10.5px;
}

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
  margin-top: 6px;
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

.step-label { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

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

/* 失败卡 */
.err-card {
  border: 1px solid #FECACA;
  background: #FEF2F2;
  border-radius: 12px;
  padding: 12px 14px;
  margin-bottom: 16px;
}

.err-title { font-size: 12.5px; font-weight: 700; color: #B91C1C; }
.err-text { font-size: 12px; color: #7F1D1D; margin-top: 4px; line-height: 1.65; }
.err-acts { margin-top: 8px; display: flex; gap: 8px; }

/* 回到最新 */
.fab {
  position: absolute;
  right: 14px;
  bottom: 150px;
  width: 30px;
  height: 30px;
  border-radius: 50%;
  background: #fff;
  border: 1px solid var(--card-border);
  box-shadow: 0 6px 16px -8px rgba(15, 23, 42, 0.3);
  display: flex;
  align-items: center;
  justify-content: center;
  color: var(--text-muted);
  cursor: pointer;
  z-index: 5;
}

.fab:hover { color: var(--primary-color); border-color: rgba(79, 70, 229, 0.4); }

.fade-enter-active, .fade-leave-active { transition: opacity 0.2s; }
.fade-enter-from, .fade-leave-to { opacity: 0; }

/* 输入区 */
.chat-foot {
  border-top: 1px solid var(--card-border);
  padding: 10px 22px 12px;
  background: #fff;
}

.ctx-chips {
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

.chip-x {
  cursor: pointer;
  font-style: normal;
  opacity: 0.6;
  padding: 0 1px;
  line-height: 1;
}

.chip-x:hover { opacity: 1; color: #EF4444; }

.input-box {
  border: 1px solid var(--card-border);
  border-radius: 14px;
  padding: 6px 8px 6px 10px;
  transition: border-color 0.18s, box-shadow 0.18s;
}

.input-box.focus {
  border-color: rgba(79, 70, 229, 0.45);
  box-shadow: 0 0 0 3px rgba(79, 70, 229, 0.09);
}

.input-box :deep(.el-textarea__inner) {
  border: none;
  box-shadow: none;
  font-size: 13px;
  line-height: 1.7;
  padding: 4px 2px;
}

.input-actions {
  display: flex;
  align-items: center;
  justify-content: space-between;
  padding: 2px 2px 0;
}

.input-hint { font-size: 10.5px; color: var(--text-light); }

.send-btn {
  height: 30px;
  padding: 0 16px;
  border-radius: 9px;
  font-weight: 700;
  font-size: 12.5px;
}

.foot-hint {
  margin-top: 7px;
  font-size: 10.5px;
  color: var(--text-light);
}

/* ---------- 右：视角 / 角色 ---------- */
.side {
  border-left: 1px solid var(--card-border);
  background: #FCFDFF;
  overflow-y: auto;
  padding: 16px 14px 20px;
}

.side-block { margin-bottom: 18px; }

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

.persp-switch {
  display: grid;
  grid-template-columns: 1fr 1fr;
  gap: 6px;
  background: #F1F5F9;
  border-radius: 11px;
  padding: 3px;
}

.persp-btn {
  display: flex;
  flex-direction: column;
  gap: 1px;
  padding: 7px 6px;
  border: none;
  border-radius: 9px;
  background: transparent;
  cursor: pointer;
  transition: all 0.18s;
}

.persp-btn .pb-name {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-muted);
}

.persp-btn .pb-aud {
  font-size: 9.5px;
  color: var(--text-light);
}

.persp-btn.on {
  background: #fff;
  box-shadow: 0 3px 10px -6px rgba(15, 23, 42, 0.35);
}

.persp-btn.on .pb-name { color: var(--primary-color); }

.persp-desc {
  margin-top: 8px;
  font-size: 10.5px;
  line-height: 1.6;
  color: var(--text-light);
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

.role-detail {
  margin-top: 8px;
  background: #fff;
  border: 1px dashed var(--card-border);
  border-radius: 11px;
  padding: 9px 11px;
}

.rd-row { display: flex; gap: 8px; padding: 3px 0; font-size: 10.5px; line-height: 1.55; }
.rd-k { width: 44px; flex-shrink: 0; color: var(--text-light); }
.rd-v { flex: 1; color: var(--text-secondary); }
.rd-v.muted { color: var(--text-light); }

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
  padding: 6px 0;
  border-bottom: 1px dashed rgba(226, 232, 240, 0.8);
}

.sk:last-of-type { border-bottom: none; }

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

.sk-ref {
  font-size: 9.5px;
  color: var(--text-light);
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  margin-top: 2px;
  opacity: 0.85;
}

.sk-fold > summary {
  cursor: pointer;
  list-style: none;
  margin-bottom: 6px;
}

.sk-fold > summary::-webkit-details-marker { display: none; }

.sk-fold > summary::after {
  content: '展开/收起';
  font-size: 9.5px;
  font-weight: 500;
  color: var(--text-light);
}

.sk-tip {
  margin-top: 8px;
  font-size: 10px;
  color: var(--text-light);
  line-height: 1.6;
}

.bind-tip {
  font-size: 11.5px;
  color: var(--text-muted);
  line-height: 1.65;
  background: #F8FAFC;
  border-radius: 9px;
  padding: 9px 11px;
}

.tgt-opt { display: flex; align-items: center; gap: 10px; }
.tgt-name { font-size: 12.5px; font-weight: 600; }
.tgt-meta { font-size: 10.5px; color: var(--text-light); }
.tgt-status { margin-left: auto; font-size: 10px; font-weight: 700; padding: 0 5px; border-radius: 4px; }
.tgt-status.on { color: #047857; background: #D1FAE5; }
.tgt-status.off { color: #64748B; background: #F1F5F9; }

@media (max-width: 1440px) {
  .insight-page { grid-template-columns: 224px minmax(0, 1fr) 274px; gap: 10px; padding: 10px; }
}

/* ==========================================================================
   第二轮视觉打磨
   目标：三栏从"贴边的三块白"变成有层次的卡片；回答从"一段段文字"变成
   结论/依据/动作/过程四级可扫读结构；所有小号灰字提到可读对比度。
   ========================================================================== */

/* 左栏 */
.pane-head {
  padding: 16px 14px 12px;
}

.brand {
  font-size: 13.5px;
  letter-spacing: -0.01em;
}

.new-btn {
  --el-button-bg-color: #EEF2FF;
  --el-button-text-color: var(--primary-color);
  --el-button-border-color: var(--tone-indigo-line);
  --el-button-hover-bg-color: #E0E7FF;
  --el-button-hover-text-color: var(--primary-color);
  --el-button-hover-border-color: var(--tone-indigo-line);
  font-weight: 700;
}

.sess-item {
  border: 1px solid transparent;
}

.sess-item.on {
  border-color: var(--tone-indigo-line);
}

.sess-item:focus-visible {
  outline: 2px solid var(--tone-indigo);
  outline-offset: 1px;
}

.sess-title {
  font-size: 12.5px;
}

.sess-meta {
  font-size: 11px;
  color: var(--text-muted);
}

.sess-foot {
  font-size: 11px;
  color: var(--text-muted);
}

/* 中栏 */
.chat-head {
  padding: 15px 22px;
  background: linear-gradient(180deg, #FFFFFF, #FCFDFF);
}

.ch-left h3 {
  font-size: 16.5px;
  letter-spacing: -0.02em;
}

.chat-body {
  padding: 22px 24px 8px;
}

.welcome {
  max-width: 720px;
  margin-top: 4vh;
}

.welcome-title {
  font-size: 26px;
  line-height: 1.25;
}

.welcome-sub {
  font-size: 13px;
  color: var(--text-muted);
  max-width: 62ch;
}

/* 建议问题：两列卡片，比一列长条更省视线、也更像"可选项" */
.sugs {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 10px;
}

.sug {
  align-items: flex-start;
  padding: 12px 14px;
  border-radius: var(--radius-md);
  line-height: 1.55;
  background: #fff;
  box-shadow: 0 1px 2px rgba(15, 23, 42, 0.03);
}

.sug-icon {
  margin-top: 2px;
}

.sug:hover {
  transform: translateY(-1px);
  box-shadow: var(--shadow-soft);
}

.welcome-grid {
  gap: 12px;
}

.wg-item {
  border-style: solid;
  border-color: #EEF2F7;
  border-radius: var(--radius-md);
  background: #fff;
}

.wg-text {
  color: var(--text-muted);
  font-size: 11.5px;
}

/* 回答卡：结论用左侧色条 + 更大字号，正文负责解释 */
.answer {
  border-radius: var(--radius-lg);
  padding: 14px 16px 16px;
  box-shadow: 0 10px 30px -22px rgba(15, 23, 42, 0.35);
}

.answer:hover {
  border-color: #DDE3EE;
}

.ans-head {
  padding-bottom: 10px;
  border-bottom: 1px solid #F4F6FA;
  margin-bottom: 12px;
}

.ans-conclusion {
  position: relative;
  padding: 2px 0 12px 14px;
  border-bottom: none;
  margin-bottom: 4px;
  font-size: 15px;
  line-height: 1.6;
}

.ans-conclusion::before {
  content: '';
  position: absolute;
  left: 0;
  top: 4px;
  bottom: 12px;
  width: 3px;
  border-radius: 3px;
  background: linear-gradient(180deg, #6366F1, #3B82F6);
}

.ans-body {
  font-size: 13px;
  line-height: 1.85;
  color: var(--text-secondary);
  padding-top: 6px;
}

/* 依据 / 动作 / 执行过程：三段统一成"可展开的浅色区块" */
.ev-block,
.steps,
.act-block {
  margin-top: 10px;
  border-radius: var(--radius-md);
  background: #FCFDFF;
}

.ev-block > summary,
.steps > summary {
  font-size: 12px;
  color: var(--text-secondary);
  padding: 2px 0;
}

.ev-block[open] > summary,
.steps[open] > summary {
  margin-bottom: 6px;
  padding-bottom: 6px;
  border-bottom: 1px dashed #EDF1F7;
}

.ev {
  border-radius: 8px;
  padding: 6px 8px;
}

.ev:hover {
  background: #fff;
}

.ev-title {
  font-size: 12px;
  color: var(--text-primary);
  font-weight: 600;
}

.ev-src {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 10px;
  color: var(--text-light);
  font-weight: 400;
}

.ev-detail {
  font-size: 11.5px;
  color: var(--text-muted);
  line-height: 1.65;
}

.block-title {
  font-size: 11px;
  letter-spacing: 0.05em;
  text-transform: uppercase;
  color: var(--text-light);
  margin-bottom: 7px;
}

.act {
  border-radius: var(--radius-sm);
  transition: all 0.18s ease;
}

.act:hover {
  border-color: var(--tone-indigo-line);
  background: #F7F8FF;
  transform: translateY(-1px);
}

.step {
  padding: 4px 0;
  font-size: 11.5px;
}

.step-ref {
  font-size: 10.5px;
  color: var(--text-muted);
}

/* 输入区 */
.chat-foot {
  padding: 12px 24px 14px;
  background: linear-gradient(180deg, rgba(252, 253, 255, 0) 0%, #FFFFFF 40%);
}

.input-box {
  border-radius: var(--radius-lg);
  transition: box-shadow 0.2s ease, border-color 0.2s ease;
}

.input-box.focus {
  box-shadow: 0 0 0 3px var(--primary-glow);
}

.foot-hint {
  font-size: 10.5px;
  color: var(--text-muted);
}

/* 右栏 */
.pane.side {
  background: #FCFDFF;
  overflow-y: auto;
}

.side-block {
  padding: 14px 14px 12px;
}

.side-title {
  font-size: 11px;
  font-weight: 800;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--text-light);
  margin-bottom: 9px;
}

.side-title .muted {
  font-weight: 500;
  letter-spacing: 0;
  text-transform: none;
}

.persp-switch {
  background: #EEF2F7;
  border-radius: 11px;
  padding: 3px;
}

.persp-btn.on {
  box-shadow: 0 2px 6px -3px rgba(15, 23, 42, 0.3);
}

.persp-desc {
  font-size: 11px;
  color: var(--text-muted);
  line-height: 1.65;
}

.role-card {
  border-radius: var(--radius-md);
}

.role-detail {
  border-radius: var(--radius-md);
  background: #fff;
}

.sk-name {
  font-size: 11.5px;
}

.sk-tip {
  color: var(--text-muted);
}

@media (max-width: 1280px) {
  .sugs { grid-template-columns: minmax(0, 1fr); }
  .welcome-grid { grid-template-columns: minmax(0, 1fr); }
}


@media (max-width: 1200px) {
  .insight-page { grid-template-columns: 200px minmax(0, 1fr); }
  .side { display: none; }
}
</style>
