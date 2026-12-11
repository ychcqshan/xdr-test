<template>
  <div class="board-page">
    <header class="board-hd">
      <div class="hd-left">
        <BoardSwitch />
        <div class="hd-title">
          <h2>管理视图</h2>
          <span class="hd-sub">看趋势、看影响面、看整改归谁 — 面向领导与安全负责人</span>
        </div>
      </div>
      <div class="hd-right">
        <span v-if="board" class="meta">
          {{ board.generatedAt }} 生成 · 聚合 {{ board.costMs }}ms
        </span>
        <el-button size="small" :loading="loading" @click="load">
          <el-icon><Refresh /></el-icon>
          <span style="margin-left: 4px">刷新</span>
        </el-button>
      </div>
    </header>

    <div v-if="error" class="err-box">
      看板数据加载失败：{{ error }}
      <el-button size="small" text type="primary" @click="load">重试</el-button>
    </div>

    <div v-if="loading && !board" class="skeleton">
      <div class="sk-line" v-for="i in 3" :key="i"></div>
    </div>

    <template v-if="board">
      <!-- 一句话态势 -->
      <section class="verdict" :class="'v-' + board.verdict.level.toLowerCase()">
        <div class="v-mark"></div>
        <div class="v-body">
          <div class="v-title">{{ board.verdict.title }}</div>
          <p class="v-text">{{ board.verdict.text }}</p>
        </div>
        <div class="v-side">
          <div v-for="s in board.verdict.sides" :key="s.label" class="vs">
            <span>{{ s.label }}</span>
            <b>{{ s.value }}</b>
          </div>
        </div>
      </section>

      <!-- 五项 KPI -->
      <section class="kpis">
        <div
          v-for="k in board.kpis"
          :key="k.key"
          class="kpi"
          :class="['t-' + k.tone, { 'is-gap': k.dataStatus === 'gap' }]"
        >
          <div class="k-label">{{ k.label }}</div>
          <div class="k-val">
            <template v-if="k.dataStatus === 'gap'"><span class="dash">—</span></template>
            <template v-else>
              {{ k.value }}<small v-if="k.unit">{{ k.unit }}</small>
            </template>
          </div>
          <div class="k-note">{{ k.note }}</div>
        </div>
      </section>

      <!-- 部门排名 + 合规 -->
      <section class="row">
        <div class="card">
          <div class="card-hd">
            <h3>部门风险排名</h3>
            <span class="hint">风险分 = 高危及以上 ×3 + 离线 ×1</span>
          </div>
          <div v-if="board.departments.dataStatus === 'gap' || board.departments.dataStatus === 'empty'" class="gap-tip">
            {{ board.departments.gapReason }}
            <router-link class="gap-link" to="/assets">去补录</router-link>
          </div>
          <div class="tbl-wrap">
            <table class="tbl">
              <thead>
                <tr>
                  <th>部门</th>
                  <th class="num">终端</th>
                  <th class="num">高危告警</th>
                  <th class="num">离线终端</th>
                  <th class="num">已登记责任人</th>
                  <th class="num">风险分</th>
                  <th>风险</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="d in board.departments.rows" :key="d.department" :class="{ hot: d.risk === 'HIGH' }">
                  <td>
                    <span :class="{ 'dept-none': d.department === '未登记部门' }">{{ d.department }}</span>
                  </td>
                  <td class="num">{{ d.total }}</td>
                  <td class="num" :class="{ danger: d.high > 0 }">{{ d.high }}</td>
                  <td class="num">{{ d.offline }}</td>
                  <td class="num">{{ d.withOwner }}/{{ d.total }}</td>
                  <td class="num">{{ d.riskScore }}</td>
                  <td>
                    <span class="tag" :class="'r-' + d.risk.toLowerCase()">{{ riskLabel(d.risk) }}</span>
                  </td>
                </tr>
                <tr v-if="board.departments.rows.length === 0">
                  <td colspan="7" class="empty-cell">暂无终端数据</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <div class="card">
          <div class="card-hd">
            <h3>合规达标情况</h3>
            <span class="hint">等保 2.0 三级 · 终端安全</span>
          </div>
          <div class="comp">
            <div class="comp-top">
              <div class="big">
                <template v-if="board.compliance.rate === null"><span class="dash">—</span></template>
                <template v-else>{{ board.compliance.rate }}<small>%</small></template>
              </div>
              <div class="txt">
                <template v-if="board.compliance.total === 0">尚无检查结果</template>
                <template v-else>
                  达标 {{ board.compliance.pass }} 项 · 警告 {{ board.compliance.warn }} 项<br />
                  不达标 {{ board.compliance.fail }} 项
                </template>
                <div class="sub">已覆盖 {{ board.compliance.coveredAgents }}/{{ board.compliance.agentTotal }} 台</div>
              </div>
            </div>
            <div v-if="board.compliance.total > 0" class="stack">
              <i :style="{ width: pct(board.compliance.pass) + '%', background: '#1f8a5b' }"></i>
              <i :style="{ width: pct(board.compliance.warn) + '%', background: '#b8791a' }"></i>
              <i :style="{ width: pct(board.compliance.fail) + '%', background: '#d93a2b' }"></i>
            </div>
            <div v-if="board.compliance.rateNote || board.compliance.gapReason" class="comp-note">
              {{ board.compliance.rateNote || board.compliance.gapReason }}
            </div>
            <div class="gap-list">
              <div v-for="(g, i) in board.compliance.gaps" :key="i" class="gap-item">
                <span class="idx">{{ i + 1 }}</span>
                <div class="txt">
                  {{ g.item || g.standard }}
                  <em>{{ g.message }} · {{ g.hostname }} · 责任部门：{{ g.owner }}</em>
                </div>
              </div>
              <div v-if="board.compliance.gaps.length === 0 && board.compliance.total > 0" class="gap-none">
                没有不达标项
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- 效能 + 事件 -->
      <section class="row">
        <div class="card">
          <div class="card-hd">
            <h3>运营效能</h3>
            <span class="hint">处置闭环相关指标</span>
          </div>
          <div class="eff">
            <div v-for="it in board.efficiency.items" :key="it.key" class="eff-i">
              <div class="k">{{ it.label }}</div>
              <div class="v" :class="{ dash: it.value === null }">
                <template v-if="it.value === null">—</template>
                <template v-else>{{ it.value }}<small v-if="it.unit">{{ it.unit }}</small></template>
              </div>
              <div class="n">{{ it.note }}</div>
            </div>
          </div>
        </div>

        <div class="card">
          <div class="card-hd">
            <h3>重点事件</h3>
            <span class="hint">
              最近高危及以上告警
              <template v-if="board.events.rows.length"> · {{ board.events.rows.length }} 条</template>
            </span>
          </div>
          <div v-if="board.events.rows.length === 0" class="gap-tip">
            {{ board.events.gapReason || '暂无高危告警' }}
          </div>
          <div class="tl">
            <div v-for="(e, i) in board.events.rows" :key="i" class="tl-i">
              <span class="tl-dot" :class="'lv-' + e.level.toLowerCase()"></span>
              <div class="tl-b">
                {{ e.title }}
                <em>{{ e.time }} · {{ e.level }} · {{ e.hostname }} · {{ e.state }}</em>
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- 待决策 -->
      <section class="card">
        <div class="card-hd">
          <h3>需要决策的事项</h3>
          <span class="hint">
            {{ board.decisions.rows.length }} 项 · 只列需要拍板的事，不替你下结论
          </span>
        </div>
        <div v-if="board.decisions.rows.length === 0" class="gap-tip">
          {{ board.decisions.gapReason || '当前没有需要上报决策的事项' }}
        </div>
        <div class="decide">
          <div v-for="(d, i) in board.decisions.rows" :key="i" class="dc" :class="'t-' + d.tone">
            <div class="hd">
              <b>{{ d.title }}</b>
              <span class="tag" :class="'tag-' + d.tone">{{ d.tag }}</span>
            </div>
            <p>{{ d.detail }}</p>
            <div class="acts">
              <router-link
                v-for="(a, j) in d.actions"
                :key="j"
                class="act-link"
                :to="a.includes('运营') ? '/board/ops' : a.includes('资产') ? '/assets' : '/alerts'"
              >
                {{ a }}
              </router-link>
            </div>
          </div>
        </div>
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { onMounted, ref } from 'vue'
import BoardSwitch from '@/components/board/BoardSwitch.vue'
import { getManageBoard } from '@/api/board'
import type { ManageBoard } from '@/api/board'

const board = ref<ManageBoard | null>(null)
const loading = ref(false)
const error = ref('')

async function load() {
  loading.value = true
  error.value = ''
  try {
    const res: any = await getManageBoard()
    board.value = res.data as ManageBoard
  } catch (e: any) {
    error.value = e?.message || '请求失败'
  } finally {
    loading.value = false
  }
}

function riskLabel(risk: string) {
  return risk === 'HIGH' ? '高' : risk === 'MEDIUM' ? '中' : '低'
}

function pct(n: number) {
  const t = board.value?.compliance.total || 0
  return t === 0 ? 0 : Math.round((n * 100) / t)
}

onMounted(load)
</script>

<style scoped>
.board-page {
  padding: 20px 24px 32px;
  min-height: 100%;
  background: var(--bg-color);
}

/* ---------- 头部 ---------- */
.board-hd {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 18px;
}

.hd-left {
  display: flex;
  align-items: center;
  gap: 16px;
}

.hd-title h2 {
  margin: 0;
  font-size: 17px;
  font-weight: 700;
  color: var(--text-primary);
  letter-spacing: -0.2px;
}

.hd-sub {
  font-size: 12px;
  color: var(--text-muted);
}

.hd-right {
  display: flex;
  align-items: center;
  gap: 12px;
}

.meta {
  font-size: 11.5px;
  color: var(--text-light);
  font-variant-numeric: tabular-nums;
}

.err-box {
  margin-bottom: 14px;
  padding: 10px 14px;
  border-radius: 10px;
  background: #fef2f2;
  border: 1px solid #fecaca;
  color: #b91c1c;
  font-size: 13px;
}

.skeleton {
  display: flex;
  flex-direction: column;
  gap: 12px;
}

.sk-line {
  height: 96px;
  border-radius: 16px;
  background: linear-gradient(90deg, #f1f5f9 25%, #e2e8f0 37%, #f1f5f9 63%);
  background-size: 400% 100%;
  animation: sk 1.4s ease infinite;
}

@keyframes sk {
  0% { background-position: 100% 50%; }
  100% { background-position: 0 50%; }
}

/* ---------- 态势结论 ---------- */
.verdict {
  display: flex;
  align-items: stretch;
  gap: 18px;
  padding: 18px 20px;
  border-radius: 16px;
  background: var(--card-bg);
  border: 1px solid var(--card-border);
  box-shadow: var(--shadow-soft);
  margin-bottom: 16px;
}

.v-mark {
  width: 4px;
  border-radius: 4px;
  background: var(--text-light);
  flex: 0 0 4px;
}

.v-alert .v-mark { background: #dc2626; }
.v-attention .v-mark { background: #d97706; }
.v-calm .v-mark { background: #059669; }

.v-body {
  flex: 1;
  min-width: 0;
}

.v-title {
  font-size: 15px;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 6px;
}

.v-text {
  margin: 0;
  font-size: 13px;
  line-height: 1.7;
  color: var(--text-secondary);
}

.v-side {
  display: flex;
  gap: 22px;
  align-items: center;
  padding-left: 18px;
  border-left: 1px dashed #e2e8f0;
}

.vs {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 64px;
}

.vs span {
  font-size: 11.5px;
  color: var(--text-muted);
}

.vs b {
  font-size: 14px;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}

/* ---------- KPI ---------- */
.kpis {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.kpi {
  padding: 14px 16px;
  border-radius: 14px;
  background: var(--card-bg);
  border: 1px solid var(--card-border);
  box-shadow: var(--shadow-soft);
  position: relative;
  overflow: hidden;
}

.kpi::after {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  width: 3px;
  height: 100%;
  background: #cbd5e1;
}

.kpi.t-red::after { background: #dc2626; }
.kpi.t-amber::after { background: #d97706; }
.kpi.t-green::after { background: #059669; }
.kpi.t-gray::after { background: #cbd5e1; }

.kpi.is-gap {
  background: #fbfcfe;
  border-style: dashed;
}

.k-label {
  font-size: 12px;
  color: var(--text-muted);
  margin-bottom: 6px;
}

.k-val {
  font-size: 22px;
  font-weight: 700;
  color: var(--text-primary);
  line-height: 1.1;
  font-variant-numeric: tabular-nums;
}

.k-val small {
  font-size: 12px;
  font-weight: 500;
  color: var(--text-muted);
  margin-left: 3px;
}

.k-note {
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--text-light);
  line-height: 1.5;
}

.dash {
  color: var(--text-light);
  font-weight: 500;
}

/* ---------- 卡片 ---------- */
.row {
  display: grid;
  grid-template-columns: minmax(0, 1.25fr) minmax(0, 1fr);
  align-items: start;
  gap: 14px;
  margin-bottom: 14px;
}

.card {
  background: var(--card-bg);
  border: 1px solid var(--card-border);
  border-radius: 16px;
  box-shadow: var(--shadow-soft);
  overflow: hidden;
}

.card-hd {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 12px;
  padding: 14px 16px 10px;
  border-bottom: 1px solid #f1f5f9;
}

.card-hd h3 {
  margin: 0;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--text-primary);
}

.hint {
  font-size: 11.5px;
  color: var(--text-light);
}

.gap-tip {
  margin: 10px 16px;
  padding: 8px 12px;
  border-radius: 8px;
  background: #fffbeb;
  border: 1px solid #fde68a;
  color: #92400e;
  font-size: 12px;
  line-height: 1.6;
}

.gap-link {
  margin-left: 6px;
  color: var(--primary-color);
  text-decoration: none;
  font-weight: 500;
}

/* ---------- 表格 ---------- */
.tbl-wrap {
  overflow-x: auto;
}

.tbl {
  width: 100%;
  border-collapse: collapse;
  font-size: 12.5px;
}

.tbl th {
  text-align: left;
  padding: 8px 14px;
  font-weight: 600;
  font-size: 11.5px;
  color: var(--text-muted);
  background: #fafbfc;
  white-space: nowrap;
}

.tbl td {
  padding: 9px 14px;
  border-top: 1px solid #f1f5f9;
  color: var(--text-secondary);
}

.tbl .num {
  text-align: right;
  font-variant-numeric: tabular-nums;
}

.tbl tr.hot td {
  background: #fffbfb;
}

.tbl td.danger {
  color: #dc2626;
  font-weight: 600;
}

.dept-none {
  color: var(--text-light);
  font-style: italic;
}

.empty-cell {
  text-align: center;
  color: var(--text-light);
  padding: 20px 0 !important;
}

.tag {
  display: inline-block;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  border: 1px solid transparent;
}

.r-high { color: #b91c1c; background: #fef2f2; border-color: #fecaca; }
.r-medium { color: #b45309; background: #fffbeb; border-color: #fde68a; }
.r-low { color: #047857; background: #ecfdf5; border-color: #a7f3d0; }

.tag-red { color: #b91c1c; background: #fef2f2; border-color: #fecaca; }
.tag-amber { color: #b45309; background: #fffbeb; border-color: #fde68a; }

/* ---------- 合规 ---------- */
.comp {
  padding: 14px 16px 16px;
}

.comp-top {
  display: flex;
  align-items: center;
  gap: 16px;
  margin-bottom: 12px;
}

.comp-top .big {
  font-size: 30px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1;
  letter-spacing: -1px;
}

.comp-top .big small {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-muted);
}

.comp-top .txt {
  font-size: 12.5px;
  color: var(--text-secondary);
  line-height: 1.6;
}

.comp-top .sub {
  font-size: 11.5px;
  color: var(--text-light);
  margin-top: 2px;
}

.stack {
  display: flex;
  height: 8px;
  border-radius: 999px;
  overflow: hidden;
  background: #f1f5f9;
  margin-bottom: 12px;
}

.stack i {
  display: block;
  height: 100%;
}

.comp-note {
  font-size: 11.5px;
  color: var(--text-light);
  margin-bottom: 8px;
}

.gap-list {
  border-top: 1px dashed #e2e8f0;
  padding-top: 8px;
}

.gap-item {
  display: flex;
  gap: 8px;
  padding: 6px 0;
}

.gap-item .idx {
  flex: 0 0 18px;
  height: 18px;
  border-radius: 5px;
  background: #f1f5f9;
  color: var(--text-muted);
  font-size: 11px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 600;
}

.gap-item .txt {
  font-size: 12.5px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.gap-item em {
  display: block;
  font-style: normal;
  font-size: 11.5px;
  color: var(--text-light);
  margin-top: 2px;
}

.gap-none {
  font-size: 12px;
  color: #047857;
}

/* ---------- 效能 ---------- */
.eff {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  gap: 1px;
  background: #f1f5f9;
}

.eff-i {
  background: var(--card-bg);
  padding: 14px 16px;
}

.eff-i .k {
  font-size: 12px;
  color: var(--text-muted);
  margin-bottom: 6px;
}

.eff-i .v {
  font-size: 20px;
  font-weight: 700;
  color: var(--text-primary);
  line-height: 1.2;
  font-variant-numeric: tabular-nums;
}

.eff-i .v small {
  font-size: 12px;
  color: var(--text-muted);
  margin-left: 2px;
}

.eff-i .n {
  margin-top: 5px;
  font-size: 11.5px;
  color: var(--text-light);
}

/* ---------- 时间线 ---------- */
.tl {
  padding: 12px 16px 14px;
}

.tl-i {
  display: flex;
  gap: 10px;
  padding: 7px 0;
}

.tl-dot {
  flex: 0 0 8px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-top: 5px;
  background: #cbd5e1;
}

.lv-critical { background: #dc2626; }
.lv-high { background: #ea580c; }
.lv-medium { background: #d97706; }
.lv-low { background: #65a30d; }

.tl-b {
  font-size: 12.5px;
  color: var(--text-secondary);
  line-height: 1.5;
}

.tl-b em {
  display: block;
  font-style: normal;
  font-size: 11.5px;
  color: var(--text-light);
}

/* ---------- 决策 ---------- */
.decide {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(260px, 1fr));
  gap: 12px;
  padding: 14px 16px 16px;
}

.dc {
  border: 1px solid #eef2f7;
  border-radius: 12px;
  padding: 12px 14px;
  background: #fcfdff;
}

.dc.t-red { border-color: #fecaca; background: #fffafa; }
.dc.t-amber { border-color: #fde68a; background: #fffdf7; }

.dc .hd {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 6px;
}

.dc .hd b {
  font-size: 13px;
  color: var(--text-primary);
}

.dc p {
  margin: 0 0 10px;
  font-size: 12px;
  line-height: 1.6;
  color: var(--text-secondary);
}

.acts {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.act-link {
  font-size: 12px;
  padding: 3px 10px;
  border-radius: 7px;
  border: 1px solid #e2e8f0;
  color: var(--text-secondary);
  text-decoration: none;
  transition: all 0.15s ease;
}

.act-link:hover {
  border-color: var(--primary-color);
  color: var(--primary-color);
  background: rgba(79, 70, 229, 0.04);
}

@media (max-width: 1360px) {
  .kpis { grid-template-columns: repeat(3, minmax(0, 1fr)); }
  .row { grid-template-columns: minmax(0, 1fr); }
}
</style>
