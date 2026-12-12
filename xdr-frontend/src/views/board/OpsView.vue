<template>
  <div class="board-page">
    <header class="board-hd">
      <div class="hd-left">
        <BoardSwitch />
        <div class="hd-title">
          <h2>运营视图</h2>
          <span class="hd-sub">看现象、看证据、看操作顺序 — 面向值班与安全运营</span>
        </div>
      </div>
      <div class="hd-right">
        <span v-if="board" class="board-chip">数据截止 <b>{{ board.generatedAt }}</b></span>
        <span v-if="board" class="board-chip">聚合 <b>{{ board.costMs }}ms</b></span>
        <el-button size="small" :loading="loading" @click="load">
          <el-icon><Refresh /></el-icon>
          <span style="margin-left: 4px">刷新</span>
        </el-button>
      </div>
    </header>

    <div v-if="error" class="board-err">
      <el-icon><WarningFilled /></el-icon>
      <span>看板数据加载失败：{{ error }}</span>
      <el-button size="small" text type="primary" @click="load">重试</el-button>
    </div>

    <div v-if="loading && !board" class="board-skeleton">
      <div class="sk-line" v-for="i in 3" :key="i"></div>
    </div>

    <template v-if="board">
      <!-- 班次 -->
      <section class="shift">
        <div class="sh-left">
          <div class="sh-name">
            <span class="pulse"></span>
            {{ board.shift.name }}
            <span class="sh-badge">值班中</span>
          </div>
          <div class="sh-bar" role="progressbar" :aria-valuenow="board.shift.progress" aria-valuemin="0" aria-valuemax="100">
            <i :style="{ width: board.shift.progress + '%' }"></i>
          </div>
          <div class="sh-note">
            已过 <b>{{ board.shift.elapsedMinutes }}</b> 分钟 · 剩余
            <b>{{ board.shift.remainMinutes }}</b> 分钟 · 进度
            <b>{{ board.shift.progress }}%</b>
          </div>
        </div>
        <div class="sh-stats">
          <div v-for="s in board.shift.stats" :key="s.label" class="sh-stat" :class="'t-' + s.tone">
            <b>{{ s.value }}</b>
            <span>{{ s.label }}</span>
          </div>
        </div>
      </section>

      <section class="row row-main">
        <!-- 今日待办 -->
        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><List /></el-icon></span>
              <h3>今日待办队列</h3>
              <span class="bh-cnt" v-if="board.queue.total">{{ board.queue.total }}</span>
            </div>
            <span class="hint">按 CRITICAL › HIGH › MEDIUM › LOW 排序</span>
          </div>
          <div v-if="board.queue.rows.length === 0" class="board-gap gap-quiet">
            <el-icon><InfoFilled /></el-icon>
            <span>{{ board.queue.gapReason || '当前没有待处置告警' }}</span>
          </div>
          <div class="board-tbl-wrap">
            <table class="board-tbl">
              <thead>
                <tr>
                  <th style="width: 92px">优先级</th>
                  <th style="width: 150px">终端</th>
                  <th>告警摘要</th>
                  <th style="width: 150px">类型</th>
                  <th style="width: 150px">时间</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in board.queue.rows" :key="i" :class="{ p0: r.priority === 'P0' }">
                  <td>
                    <span class="pri" :class="'pri-' + r.priority.toLowerCase()">{{ r.priority }}</span>
                  </td>
                  <td class="host">{{ r.hostname }}</td>
                  <td class="title-cell" :title="r.title">{{ r.title }}</td>
                  <td><span class="board-tag t-gray" :title="r.threatType">{{ threatLabel(r.threatType) }}</span></td>
                  <td class="time">{{ r.time }}</td>
                </tr>
                <tr v-if="board.queue.rows.length === 0">
                  <td colspan="5" class="empty-cell">队列为空</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="board-foot">
            <span>队列只列未闭环告警，处置后自动移出</span>
            <router-link to="/alerts">前往威胁告警逐条处置 →</router-link>
          </div>
        </div>

        <!-- 处置工作台 -->
        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><Monitor /></el-icon></span>
              <h3>处置工作台</h3>
            </div>
            <span class="hint">聚焦队列首条告警所在终端</span>
          </div>
          <div v-if="board.workbench.dataStatus !== 'ok'" class="board-gap gap-quiet">
            <el-icon><InfoFilled /></el-icon>
            <span>{{ board.workbench.gapReason || '暂无可聚焦终端' }}</span>
          </div>
          <div v-else class="wb">
            <div class="wb-hd">
              <div class="wb-id">
                <span class="wb-name">{{ board.workbench.hostname }}</span>
                <span class="board-tag" :class="board.workbench.status === 'ONLINE' ? 't-green' : 't-amber'">
                  {{ board.workbench.status === 'ONLINE' ? '在线' : '离线' }}
                </span>
              </div>
              <div class="wb-meta">
                <span><el-icon><Position /></el-icon>{{ board.workbench.ip }}</span>
                <span><el-icon><Cpu /></el-icon>{{ board.workbench.osType }} {{ board.workbench.osVersion }}</span>
                <span><el-icon><OfficeBuilding /></el-icon>{{ board.workbench.department || '未登记部门' }}</span>
              </div>
            </div>

            <div class="wb-counts">
              <div v-for="c in countItems" :key="c.key" class="wc">
                <b>{{ c.value }}</b>
                <span>{{ c.label }}</span>
              </div>
            </div>

            <div class="wb-alerts">
              <div class="wb-sub">该终端待处置</div>
              <div v-for="(a, i) in board.workbench.recentAlerts" :key="i" class="wba">
                <span class="dot" :class="'lv-' + a.level.toLowerCase()"></span>
                <span class="wba-t" :title="a.title">{{ a.title }}</span>
                <span class="wba-m">{{ a.time }}</span>
              </div>
              <div v-if="!board.workbench.recentAlerts?.length" class="gap-none">
                <el-icon><Select /></el-icon> 无待处置告警
              </div>
            </div>

            <div class="wb-acts">
              <router-link class="act-link primary" :to="'/assets/' + board.workbench.agentId">查看资产详情</router-link>
              <router-link class="act-link" to="/alerts">去处置</router-link>
            </div>
          </div>
        </div>
      </section>

      <section class="row">
        <!-- 误报治理 -->
        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><Filter /></el-icon></span>
              <h3>误报治理</h3>
            </div>
            <span class="hint">按威胁类型看告警量 · 已忽略 {{ board.falsePositive.ignoredCount }} 条</span>
          </div>
          <div class="board-gap gap-quiet">
            <el-icon><InfoFilled /></el-icon>
            <span>{{ board.falsePositive.gapReason }}</span>
          </div>
          <div class="board-tbl-wrap">
            <table class="board-tbl">
              <thead>
                <tr>
                  <th>威胁类型</th>
                  <th class="fp-col">告警量</th>
                  <th class="num" style="width: 76px">已忽略</th>
                  <th style="width: 200px">判断</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in board.falsePositive.rows" :key="i">
                  <td>{{ r.type }}</td>
                  <td class="fp-cell">
                    <span class="fp-bar"><i :style="{ width: sharePct(r.count) + '%' }"></i></span>
                    <b>{{ r.count }}</b>
                  </td>
                  <td class="num">{{ r.ignored }}</td>
                  <td class="verdict-cell">{{ r.verdict }}</td>
                </tr>
                <tr v-if="board.falsePositive.rows.length === 0">
                  <td colspan="4" class="empty-cell">暂无告警数据</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- 值班交接 -->
        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><Files /></el-icon></span>
              <h3>值班交接</h3>
            </div>
            <span class="hint">按当前未闭环告警生成</span>
          </div>
          <div class="ho">
            <div v-for="(it, i) in board.handover.items" :key="i" class="ho-i">
              <div class="ho-k">{{ it.label }}</div>
              <div class="ho-v">{{ it.value }}</div>
              <div class="ho-n">{{ it.note }}</div>
            </div>
          </div>
          <div class="board-foot">
            <span>交接说明由值班人填写，系统只列未闭环项</span>
          </div>
        </div>
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
import {
  Refresh, WarningFilled, InfoFilled, List, Monitor, Position, Cpu, OfficeBuilding, Select, Filter, Files
} from '@element-plus/icons-vue'
import BoardSwitch from '@/components/board/BoardSwitch.vue'
import { getOpsBoard } from '@/api/board'
import type { OpsBoard } from '@/api/board'

const board = ref<OpsBoard | null>(null)
const loading = ref(false)
const error = ref('')

const COUNT_LABELS: Record<string, string> = {
  PROCESS: '进程',
  NETWORK: '端口',
  SOFTWARE: '软件',
  USB: 'USB',
  LOGIN: '登录',
  INTRUSION_REPORT: '入侵痕迹',
}

/** 告警类型码 → 值班看得懂的话；未知码原样显示，不猜 */
const THREAT_LABELS: Record<string, string> = {
  BASELINE_VIOLATION: '基线偏差',
  INTRUSION_TRACE: '入侵痕迹',
  FILELESS: '无文件攻击',
  USB_POLICY_FAILED: 'USB 管控违规',
  COMMAND_HIT: '高危命令',
  POWERSHELL: 'PowerShell 脚本',
  DECOY_FILE: '诱饵文件触发',
  SIGNATURE_HIT: '特征命中',
}

function threatLabel(code: string) {
  return THREAT_LABELS[code] || code || '—'
}

const countItems = computed(() => {
  const counts = board.value?.workbench.counts || {}
  return Object.keys(COUNT_LABELS)
    .filter((k) => counts[k] !== undefined)
    .map((k) => ({ key: k, label: COUNT_LABELS[k], value: counts[k] }))
})

/** 误报治理条形：以当前最大告警量为基准，便于横向比较量级 */
const maxCount = computed(() => {
  const rows = board.value?.falsePositive.rows || []
  return rows.reduce((m, r) => Math.max(m, Number(r.count) || 0), 0)
})

function sharePct(n: number) {
  const max = maxCount.value
  if (!max) return 0
  return Math.max(3, Math.round((Number(n) || 0) * 100 / max))
}

async function load() {
  loading.value = true
  error.value = ''
  try {
    const res: any = await getOpsBoard()
    board.value = res.data as OpsBoard
  } catch (e: any) {
    error.value = e?.message || '请求失败'
  } finally {
    loading.value = false
  }
}

onMounted(load)
</script>

<style scoped>
/* ---------- 班次 ---------- */
.shift {
  display: flex;
  align-items: center;
  gap: 26px;
  padding: 16px 20px;
  border-radius: var(--radius-lg);
  background: linear-gradient(135deg, #FFFFFF 0%, #FAFBFF 100%);
  border: 1px solid var(--card-border);
  box-shadow: var(--shadow-soft);
  margin-bottom: 16px;
  flex-wrap: wrap;
}

.sh-left {
  flex: 1;
  min-width: 280px;
}

.sh-name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 800;
  color: var(--text-primary);
  letter-spacing: -0.01em;
  margin-bottom: 10px;
}

.sh-badge {
  font-size: 10.5px;
  font-weight: 700;
  color: #047857;
  background: var(--tone-green-soft);
  border: 1px solid var(--tone-green-line);
  border-radius: 999px;
  padding: 1px 7px;
}

.pulse {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #10B981;
  box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.16);
  animation: shPulse 2s ease-out infinite;
}

@keyframes shPulse {
  0% { box-shadow: 0 0 0 0 rgba(16, 185, 129, 0.35); }
  100% { box-shadow: 0 0 0 8px rgba(16, 185, 129, 0); }
}

.sh-bar {
  height: 6px;
  border-radius: 999px;
  background: #EEF2F7;
  overflow: hidden;
  margin-bottom: 8px;
}

.sh-bar i {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, #6366F1, #3B82F6);
  transition: width 0.6s cubic-bezier(0.16, 1, 0.3, 1);
}

.sh-note {
  font-size: 11.5px;
  color: var(--text-light);
}

.sh-note b {
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
}

.sh-stats {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.sh-stat {
  min-width: 92px;
  padding: 9px 13px;
  border-radius: var(--radius-md);
  background: #fff;
  border: 1px solid #EEF2F7;
  text-align: left;
}

.sh-stat b {
  display: block;
  font-size: 19px;
  font-weight: 800;
  line-height: 1.15;
  letter-spacing: -0.02em;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}

.sh-stat span {
  font-size: 11px;
  color: var(--text-muted);
}

.sh-stat.t-red { border-color: var(--tone-red-line); background: var(--tone-red-soft); }
.sh-stat.t-red b { color: var(--tone-red); }
.sh-stat.t-amber { border-color: var(--tone-amber-line); background: var(--tone-amber-soft); }
.sh-stat.t-amber b { color: var(--tone-amber); }
.sh-stat.t-green { border-color: var(--tone-green-line); background: var(--tone-green-soft); }
.sh-stat.t-green b { color: var(--tone-green); }

/* ---------- 布局 ---------- */
.row {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr);
  align-items: stretch;
  gap: 14px;
  margin-bottom: 14px;
}

.row-main {
  grid-template-columns: minmax(0, 1.55fr) minmax(0, 1fr);
}

/* ---------- 队列 ---------- */
.pri {
  display: inline-flex;
  align-items: center;
  justify-content: center;
  min-width: 44px;
  padding: 2px 8px;
  border-radius: 7px;
  font-size: 11px;
  font-weight: 800;
  letter-spacing: 0.03em;
  border: 1px solid transparent;
}

.pri-p0 { color: #fff; background: #DC2626; box-shadow: 0 3px 8px -3px rgba(220, 38, 38, 0.5); }
.pri-p1 { color: #B45309; background: var(--tone-amber-soft); border-color: var(--tone-amber-line); }
.pri-p2 { color: #4338CA; background: var(--tone-indigo-soft); border-color: var(--tone-indigo-line); }
.pri-p3 { color: var(--text-muted); background: #F1F5F9; border-color: #E2E8F0; }

.board-tbl tbody tr.p0 td {
  background: #FFFAFA;
}

.host {
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
}

.title-cell {
  max-width: 360px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-secondary);
}

.time {
  color: var(--text-light);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

/* ---------- 工作台 ---------- */
.wb {
  padding: 16px 18px 18px;
  flex: 1;
  display: flex;
  flex-direction: column;
  gap: 14px;
}

.wb-hd {
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.wb-id {
  display: flex;
  align-items: center;
  gap: 9px;
  flex-wrap: wrap;
}

.wb-name {
  font-size: 16px;
  font-weight: 800;
  letter-spacing: -0.02em;
  color: var(--text-primary);
}

.wb-meta {
  display: flex;
  gap: 14px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--text-muted);
}

.wb-meta span {
  display: inline-flex;
  align-items: center;
  gap: 4px;
}

.wb-counts {
  display: grid;
  grid-template-columns: repeat(4, minmax(0, 1fr));
  gap: 8px;
}

.wc {
  padding: 9px 10px;
  border-radius: var(--radius-sm);
  background: #F8FAFC;
  border: 1px solid #EEF2F7;
  text-align: center;
}

.wc b {
  display: block;
  font-size: 17px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
}

.wc span {
  font-size: 10.5px;
  color: var(--text-muted);
}

.wb-alerts {
  border-top: 1px dashed #E2E8F0;
  padding-top: 10px;
}

.wb-sub {
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.04em;
  text-transform: uppercase;
  color: var(--text-light);
  margin-bottom: 7px;
}

.wba {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 5px 0;
  font-size: 12.5px;
}

.wba .dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex-shrink: 0;
  background: #CBD5E1;
}

.dot.lv-critical { background: #DC2626; }
.dot.lv-high { background: #EA580C; }
.dot.lv-medium { background: #D97706; }
.dot.lv-low { background: #65A30D; }

.wba-t {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  color: var(--text-secondary);
}

.wba-m {
  font-size: 11px;
  color: var(--text-light);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

.wb-acts {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  margin-top: auto;
}

.act-link {
  font-size: 12px;
  font-weight: 600;
  padding: 5px 12px;
  border-radius: 8px;
  border: 1px solid #E2E8F0;
  background: #fff;
  color: var(--text-secondary);
  text-decoration: none;
  transition: all 0.15s ease;
}

.act-link:hover {
  border-color: var(--primary-color);
  color: var(--primary-color);
}

.act-link.primary {
  background: var(--primary-color);
  border-color: var(--primary-color);
  color: #fff;
  box-shadow: 0 6px 14px -6px rgba(79, 70, 229, 0.55);
}

.act-link.primary:hover {
  filter: brightness(1.06);
}

.gap-none {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--tone-green);
}

/* ---------- 误报治理 ---------- */
.fp-col {
  width: 220px;
}

.fp-cell {
  display: flex;
  align-items: center;
  gap: 9px;
}

.fp-cell b {
  font-variant-numeric: tabular-nums;
  color: var(--text-primary);
  min-width: 30px;
  text-align: right;
}

.fp-bar {
  flex: 1;
  height: 6px;
  border-radius: 999px;
  background: #F1F5F9;
  overflow: hidden;
}

.fp-bar i {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, #A5B4FC, #6366F1);
}

.verdict-cell {
  font-size: 12px;
  color: var(--text-muted);
}

/* ---------- 交接 ---------- */
.ho {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1px;
  background: #F1F5F9;
  flex: 1;
}

.ho-i {
  background: var(--card-bg);
  padding: 15px 18px;
}

.ho-k {
  font-size: 12px;
  color: var(--text-muted);
  margin-bottom: 6px;
}

.ho-v {
  font-size: 20px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1.15;
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
}

.ho-n {
  margin-top: 5px;
  font-size: 11.5px;
  color: var(--text-light);
  line-height: 1.5;
}

@media (max-width: 1360px) {
  .row, .row-main { grid-template-columns: minmax(0, 1fr); }
  .wb-counts { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .ho { grid-template-columns: minmax(0, 1fr); }
}
</style>
