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
        <span v-if="board" class="board-chip">
          数据截止 <b>{{ board.generatedAt }}</b>
        </span>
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
      <!-- 一句话态势 -->
      <section class="verdict" :class="'v-' + board.verdict.level.toLowerCase()">
        <div class="v-body">
          <div class="v-kicker">
            <span class="v-mark"></span>
            当前态势
          </div>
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
          <div class="k-top">
            <div class="k-label">{{ k.label }}</div>
            <span class="k-dot" aria-hidden="true"></span>
          </div>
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
      <section class="row row-main">
        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><OfficeBuilding /></el-icon></span>
              <h3>部门风险排名</h3>
              <span class="bh-cnt" v-if="board.departments.rows.length">{{ board.departments.rows.length }}</span>
            </div>
            <span class="hint">风险分 = 高危及以上 ×3 + 离线 ×1</span>
          </div>
          <div
            v-if="board.departments.dataStatus === 'gap' || board.departments.dataStatus === 'empty'"
            class="board-gap"
          >
            <el-icon><InfoFilled /></el-icon>
            <span>
              {{ board.departments.gapReason }}
              <router-link class="gap-link" to="/assets">去补录 →</router-link>
            </span>
          </div>
          <div class="board-tbl-wrap">
            <table class="board-tbl">
              <thead>
                <tr>
                  <th>部门</th>
                  <th class="num">终端</th>
                  <th class="num">高危告警</th>
                  <th class="num">离线终端</th>
                  <th class="num">已登记责任人</th>
                  <th class="risk-col">风险分</th>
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
                  <td>
                    <div class="risk-cell">
                      <span class="risk-bar" :class="'r-' + d.risk.toLowerCase()">
                        <i :style="{ width: riskPct(d.riskScore) + '%' }"></i>
                      </span>
                      <b>{{ d.riskScore }}</b>
                      <span class="board-tag" :class="'t-' + riskTone(d.risk)">{{ riskLabel(d.risk) }}</span>
                    </div>
                  </td>
                </tr>
                <tr v-if="board.departments.rows.length === 0">
                  <td colspan="6" class="empty-cell">暂无终端数据</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><CircleCheck /></el-icon></span>
              <h3>合规达标情况</h3>
            </div>
            <span class="hint">等保 2.0 三级 · 终端安全</span>
          </div>
          <div class="comp">
            <div class="comp-top">
              <div
                class="ring"
                :style="ringStyle"
                role="img"
                :aria-label="board.compliance.rate === null ? '尚无合规结论' : '合规达标率 ' + board.compliance.rate + '%'"
              >
                <div class="ring-in">
                  <span class="ring-num">
                    <template v-if="board.compliance.rate === null">—</template>
                    <template v-else>{{ board.compliance.rate }}<small>%</small></template>
                  </span>
                  <em>达标率</em>
                </div>
              </div>
              <div class="comp-txt">
                <template v-if="board.compliance.total === 0">尚无检查结果</template>
                <template v-else>
                  <div class="ct-row"><span class="ct-dot ok"></span>达标 <b>{{ board.compliance.pass }}</b> 项</div>
                  <div class="ct-row"><span class="ct-dot warn"></span>警告 <b>{{ board.compliance.warn }}</b> 项</div>
                  <div class="ct-row"><span class="ct-dot fail"></span>不达标 <b>{{ board.compliance.fail }}</b> 项</div>
                </template>
                <div class="ct-sub">已覆盖 {{ board.compliance.coveredAgents }}/{{ board.compliance.agentTotal }} 台</div>
              </div>
            </div>
            <div v-if="board.compliance.total > 0" class="stack">
              <i :style="{ width: pct(board.compliance.pass) + '%', background: '#10B981' }"></i>
              <i :style="{ width: pct(board.compliance.warn) + '%', background: '#F59E0B' }"></i>
              <i :style="{ width: pct(board.compliance.fail) + '%', background: '#EF4444' }"></i>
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
                <el-icon><Select /></el-icon> 没有不达标项
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- 效能 + 事件 -->
      <section class="row">
        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><TrendCharts /></el-icon></span>
              <h3>运营效能</h3>
            </div>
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

        <div class="board-card">
          <div class="board-card-hd">
            <div class="bh-l">
              <span class="bh-icon"><el-icon><BellFilled /></el-icon></span>
              <h3>重点事件</h3>
              <span class="bh-cnt" v-if="board.events.rows.length">{{ board.events.rows.length }}</span>
            </div>
            <span class="hint">最近高危及以上告警</span>
          </div>
          <div v-if="board.events.rows.length === 0" class="board-gap gap-quiet">
            <el-icon><InfoFilled /></el-icon>
            <span>{{ board.events.gapReason || '暂无高危告警' }}</span>
          </div>
          <div class="tl">
            <div v-for="(e, i) in board.events.rows" :key="i" class="tl-i">
              <span class="tl-dot" :class="'lv-' + e.level.toLowerCase()"></span>
              <div class="tl-b">
                <span class="tl-t">{{ e.title }}</span>
                <em>{{ e.time }} · {{ e.level }} · {{ e.hostname }} · {{ e.state }}</em>
              </div>
            </div>
          </div>
        </div>
      </section>

      <!-- 待决策 -->
      <section class="board-card">
        <div class="board-card-hd">
          <div class="bh-l">
            <span class="bh-icon"><el-icon><Flag /></el-icon></span>
            <h3>需要决策的事项</h3>
            <span class="bh-cnt" v-if="board.decisions.rows.length">{{ board.decisions.rows.length }}</span>
          </div>
          <span class="hint">只列需要拍板的事，不替你下结论</span>
        </div>
        <div v-if="board.decisions.rows.length === 0" class="board-gap gap-quiet">
          <el-icon><InfoFilled /></el-icon>
          <span>{{ board.decisions.gapReason || '当前没有需要上报决策的事项' }}</span>
        </div>
        <div class="decide">
          <div v-for="(d, i) in board.decisions.rows" :key="i" class="dc" :class="'t-' + d.tone">
            <div class="hd">
              <b>{{ d.title }}</b>
              <span class="board-tag" :class="'t-' + d.tone">{{ d.tag }}</span>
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
import { computed, onMounted, ref } from 'vue'
import {
  Refresh, WarningFilled, InfoFilled, OfficeBuilding, CircleCheck, TrendCharts, BellFilled, Flag, Select
} from '@element-plus/icons-vue'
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

function riskTone(risk: string) {
  return risk === 'HIGH' ? 'red' : risk === 'MEDIUM' ? 'amber' : 'green'
}

/** 风险分条：以 100 为满格，超过 60 视为高位 */
function riskPct(score: number) {
  return Math.max(4, Math.min(100, Number(score) || 0))
}

function pct(n: number) {
  const t = board.value?.compliance.total || 0
  return t === 0 ? 0 : Math.round((n * 100) / t)
}

/** 达标率环形：conic-gradient 比引一个图表库轻，且不依赖 canvas 尺寸 */
const ringStyle = computed(() => {
  const rate = board.value?.compliance.rate
  if (rate === null || rate === undefined) {
    return { background: 'conic-gradient(#E2E8F0 0% 100%)' }
  }
  const deg = Math.max(0, Math.min(100, Number(rate))) * 3.6
  return { background: `conic-gradient(#4F46E5 0deg ${deg}deg, #E9EEF5 ${deg}deg 360deg)` }
})

onMounted(load)
</script>

<style scoped>
/* ---------- 态势结论 ---------- */
.verdict {
  display: flex;
  align-items: stretch;
  gap: 20px;
  padding: 18px 20px;
  border-radius: var(--radius-lg);
  background: linear-gradient(135deg, #FFFFFF 0%, #FCFDFF 100%);
  border: 1px solid var(--card-border);
  box-shadow: var(--shadow-soft);
  margin-bottom: 16px;
  position: relative;
  overflow: hidden;
}

.verdict::before {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  bottom: 0;
  width: 4px;
  background: var(--tone-slate);
}

.verdict.v-alert::before { background: var(--tone-red); }
.verdict.v-attention::before { background: var(--tone-amber); }
.verdict.v-calm::before { background: var(--tone-green); }

.verdict.v-alert { background: linear-gradient(135deg, #FFF9F9 0%, #FFFFFF 55%); }
.verdict.v-attention { background: linear-gradient(135deg, #FFFDF6 0%, #FFFFFF 55%); }
.verdict.v-calm { background: linear-gradient(135deg, #F8FEFB 0%, #FFFFFF 55%); }

.v-kicker {
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 11px;
  font-weight: 700;
  letter-spacing: 0.06em;
  text-transform: uppercase;
  color: var(--text-light);
  margin-bottom: 8px;
}

.v-mark {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: currentColor;
}

.v-body {
  flex: 1;
  min-width: 0;
  padding-left: 4px;
}

.v-title {
  font-size: 17px;
  font-weight: 800;
  letter-spacing: -0.02em;
  color: var(--text-primary);
  margin-bottom: 7px;
}

.v-text {
  margin: 0;
  font-size: 13px;
  line-height: 1.75;
  color: var(--text-secondary);
  max-width: 78ch;
}

.v-side {
  display: flex;
  gap: 10px;
  align-items: center;
  padding-left: 18px;
  border-left: 1px dashed #E2E8F0;
}

.vs {
  display: flex;
  flex-direction: column;
  gap: 3px;
  min-width: 78px;
  padding: 8px 12px;
  border-radius: var(--radius-sm);
  background: rgba(248, 250, 252, 0.85);
  border: 1px solid #EEF2F7;
}

.vs span {
  font-size: 11px;
  color: var(--text-muted);
}

.vs b {
  font-size: 15px;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.01em;
}

/* ---------- KPI ---------- */
.kpis {
  display: grid;
  grid-template-columns: repeat(5, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 16px;
}

.kpi {
  padding: 15px 16px 14px;
  border-radius: var(--radius-lg);
  background: var(--card-bg);
  border: 1px solid var(--card-border);
  box-shadow: var(--shadow-soft);
  position: relative;
  overflow: hidden;
  transition: box-shadow 0.25s ease, transform 0.25s ease;
}

.kpi:hover {
  box-shadow: var(--shadow-hover);
  transform: translateY(-2px);
}

.kpi::after {
  content: '';
  position: absolute;
  left: 0;
  top: 0;
  width: 100%;
  height: 3px;
  background: var(--tone-slate-line);
}

.kpi.t-red::after { background: linear-gradient(90deg, #EF4444, #FCA5A5); }
.kpi.t-amber::after { background: linear-gradient(90deg, #F59E0B, #FCD34D); }
.kpi.t-green::after { background: linear-gradient(90deg, #10B981, #6EE7B7); }
.kpi.t-gray::after { background: linear-gradient(90deg, #CBD5E1, #E2E8F0); }

.kpi.is-gap {
  background: #FCFDFF;
  border-style: dashed;
}

.k-top {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 8px;
}

.k-label {
  font-size: 12px;
  color: var(--text-muted);
  font-weight: 600;
}

.k-dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: var(--tone-slate-line);
}

.kpi.t-red .k-dot { background: var(--tone-red); }
.kpi.t-amber .k-dot { background: var(--tone-amber); }
.kpi.t-green .k-dot { background: var(--tone-green); }

.k-val {
  font-size: 26px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1.05;
  letter-spacing: -0.03em;
  font-variant-numeric: tabular-nums;
}

.k-val small {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
  margin-left: 3px;
  letter-spacing: 0;
}

.k-note {
  margin-top: 7px;
  font-size: 11.5px;
  color: var(--text-light);
  line-height: 1.55;
  min-height: 18px;
}

.dash {
  color: var(--text-light);
  font-weight: 600;
}

/* ---------- 布局 ---------- */
.row {
  display: grid;
  grid-template-columns: minmax(0, 1.35fr) minmax(0, 1fr);
  align-items: stretch;
  gap: 14px;
  margin-bottom: 14px;
}

.row-main {
  grid-template-columns: minmax(0, 1.5fr) minmax(0, 1fr);
}

/* ---------- 部门表 ---------- */
.board-tbl tbody tr.hot td {
  background: #FFFBFB;
}

.dept-none {
  color: var(--text-light);
  font-style: italic;
}

.board-tbl td.danger {
  color: var(--tone-red);
  font-weight: 700;
}

.risk-col {
  width: 168px;
}

.risk-cell {
  display: flex;
  align-items: center;
  gap: 8px;
  justify-content: flex-end;
}

.risk-cell b {
  font-variant-numeric: tabular-nums;
  color: var(--text-primary);
  min-width: 22px;
  text-align: right;
}

.risk-bar {
  flex: 1;
  height: 5px;
  min-width: 40px;
  border-radius: 999px;
  background: #F1F5F9;
  overflow: hidden;
}

.risk-bar i {
  display: block;
  height: 100%;
  border-radius: inherit;
}

.risk-bar.r-low i { background: #10B981; }
.risk-bar.r-medium i { background: #F59E0B; }
.risk-bar.r-high i { background: #EF4444; }

/* ---------- 合规 ---------- */
.comp {
  padding: 16px 18px 18px;
}

.comp-top {
  display: flex;
  align-items: center;
  gap: 18px;
  margin-bottom: 14px;
}

.ring {
  width: 88px;
  height: 88px;
  border-radius: 50%;
  flex-shrink: 0;
  display: grid;
  place-items: center;
  position: relative;
}

.ring-in {
  width: 68px;
  height: 68px;
  border-radius: 50%;
  background: #fff;
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  line-height: 1;
  font-size: 20px;
  font-weight: 800;
  color: var(--text-primary);
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
}

.ring-in small {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-muted);
}

.ring-in em {
  margin-top: 3px;
  font-style: normal;
  font-size: 10px;
  color: var(--text-light);
}

.comp-txt {
  font-size: 12.5px;
  color: var(--text-secondary);
  line-height: 1.7;
  min-width: 0;
}

.ct-row {
  display: flex;
  align-items: center;
  gap: 7px;
}

.ct-row b {
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}

.ct-dot {
  width: 7px;
  height: 7px;
  border-radius: 2px;
  flex-shrink: 0;
}

.ct-dot.ok { background: #10B981; }
.ct-dot.warn { background: #F59E0B; }
.ct-dot.fail { background: #EF4444; }

.ct-sub {
  margin-top: 4px;
  font-size: 11.5px;
  color: var(--text-light);
}

.stack {
  display: flex;
  height: 8px;
  border-radius: 999px;
  overflow: hidden;
  background: #F1F5F9;
  margin-bottom: 12px;
}

.stack i {
  display: block;
  height: 100%;
  transition: width 0.5s ease;
}

.comp-note {
  font-size: 11.5px;
  color: var(--text-light);
  margin-bottom: 10px;
  line-height: 1.6;
}

.gap-list {
  border-top: 1px dashed #E2E8F0;
  padding-top: 10px;
  padding-bottom: 4px;
  /* 原来 190px 装不下 4 条缺口，第 4 条会被切在中间；给到 260 并预留滚动槽位，
     出现/消失时不抖动 */
  max-height: 260px;
  overflow-y: auto;
  scrollbar-gutter: stable;
}

.gap-item {
  display: flex;
  gap: 9px;
  padding: 6px 0;
}

.gap-item .idx {
  flex: 0 0 18px;
  height: 18px;
  border-radius: 5px;
  background: #F1F5F9;
  color: var(--text-muted);
  font-size: 11px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-weight: 700;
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
  display: flex;
  align-items: center;
  gap: 6px;
  font-size: 12px;
  color: var(--tone-green);
}

/* ---------- 效能 ---------- */
.eff {
  display: grid;
  grid-template-columns: repeat(2, minmax(0, 1fr));
  /* 两行强制等高：配合 .eff-i 的垂直分布，卡片被拉高时空白均摊，
     不会出现"内容全顶在上半格、下半格空一片"的观感 */
  grid-template-rows: repeat(2, minmax(0, 1fr));
  gap: 1px;
  background: #F1F5F9;
  flex: 1;
}

.eff-i {
  background: var(--card-bg);
  padding: 16px 18px;
  transition: background 0.2s ease;
  display: flex;
  flex-direction: column;
  justify-content: center;
  min-height: 84px;
}

.eff-i:hover {
  background: #FCFDFF;
}

.eff-i .k {
  font-size: 12px;
  color: var(--text-muted);
  margin-bottom: 7px;
}

.eff-i .v {
  font-size: 22px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1.15;
  letter-spacing: -0.02em;
  font-variant-numeric: tabular-nums;
}

.eff-i .v small {
  font-size: 12px;
  color: var(--text-muted);
  margin-left: 2px;
  font-weight: 600;
}

.eff-i .n {
  margin-top: 6px;
  font-size: 11.5px;
  color: var(--text-light);
  line-height: 1.5;
}

/* ---------- 时间线 ---------- */
.tl {
  padding: 12px 18px 16px;
  /* 后端固定最多返回 6 条，原 max-height:320 比 6 条的实际高度还矮，
     必然把最后一条切掉一半；这里交给内容撑开，只在极端情况才滚动 */
  overflow-y: auto;
}

.tl-i {
  display: flex;
  gap: 10px;
  padding: 8px 0;
  border-bottom: 1px dashed #F4F6FA;
}

.tl-i:last-child {
  border-bottom: none;
}

.tl-dot {
  flex: 0 0 8px;
  width: 8px;
  height: 8px;
  border-radius: 50%;
  margin-top: 5px;
  background: #CBD5E1;
  box-shadow: 0 0 0 3px rgba(203, 213, 225, 0.2);
}

.lv-critical { background: #DC2626; box-shadow: 0 0 0 3px rgba(220, 38, 38, 0.14); }
.lv-high { background: #EA580C; box-shadow: 0 0 0 3px rgba(234, 88, 12, 0.14); }
.lv-medium { background: #D97706; box-shadow: 0 0 0 3px rgba(217, 119, 6, 0.14); }
.lv-low { background: #65A30D; box-shadow: 0 0 0 3px rgba(101, 163, 13, 0.14); }

.tl-b {
  font-size: 12.5px;
  color: var(--text-secondary);
  line-height: 1.5;
  min-width: 0;
}

.tl-t {
  display: block;
  color: var(--text-primary);
  font-weight: 600;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tl-b em {
  display: block;
  font-style: normal;
  font-size: 11.5px;
  color: var(--text-light);
  margin-top: 2px;
}

/* ---------- 决策 ---------- */
.decide {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(280px, 1fr));
  gap: 12px;
  padding: 16px 18px 18px;
}

.dc {
  border: 1px solid #EEF2F7;
  border-left: 3px solid #E2E8F0;
  border-radius: var(--radius-md);
  padding: 13px 15px;
  background: #FCFDFF;
  transition: box-shadow 0.2s ease, transform 0.2s ease;
}

.dc:hover {
  box-shadow: var(--shadow-soft);
  transform: translateY(-1px);
}

.dc.t-red { border-left-color: var(--tone-red); background: #FFFBFB; }
.dc.t-amber { border-left-color: var(--tone-amber); background: #FFFDF7; }

.dc .hd {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  margin-bottom: 7px;
}

.dc .hd b {
  font-size: 13.5px;
  color: var(--text-primary);
  letter-spacing: -0.01em;
}

.dc p {
  margin: 0 0 11px;
  font-size: 12.5px;
  line-height: 1.65;
  color: var(--text-secondary);
}

.acts {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
}

.act-link {
  font-size: 12px;
  font-weight: 600;
  padding: 4px 11px;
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
  background: rgba(79, 70, 229, 0.04);
}

@media (max-width: 1500px) {
  .kpis { grid-template-columns: repeat(3, minmax(0, 1fr)); }
}

@media (max-width: 1360px) {
  .kpis { grid-template-columns: repeat(2, minmax(0, 1fr)); }
  .row, .row-main { grid-template-columns: minmax(0, 1fr); }
  .verdict { flex-direction: column; }
  .v-side { border-left: none; border-top: 1px dashed #E2E8F0; padding-left: 0; padding-top: 12px; flex-wrap: wrap; }
}
</style>
