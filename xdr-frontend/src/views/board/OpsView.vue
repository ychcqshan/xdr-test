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
        <span v-if="board" class="meta">{{ board.generatedAt }} 生成 · 聚合 {{ board.costMs }}ms</span>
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
      <!-- 班次 -->
      <section class="shift">
        <div class="sh-left">
          <div class="sh-name">
            <span class="pulse"></span>
            {{ board.shift.name }}
          </div>
          <div class="sh-bar">
            <i :style="{ width: board.shift.progress + '%' }"></i>
          </div>
          <div class="sh-note">
            已过 {{ board.shift.elapsedMinutes }} 分钟 · 剩余 {{ board.shift.remainMinutes }} 分钟 ·
            进度 {{ board.shift.progress }}%
          </div>
        </div>
        <div class="sh-stats">
          <div v-for="s in board.shift.stats" :key="s.label" class="sh-stat" :class="'t-' + s.tone">
            <b>{{ s.value }}</b>
            <span>{{ s.label }}</span>
          </div>
        </div>
      </section>

      <section class="row">
        <!-- 今日待办 -->
        <div class="card">
          <div class="card-hd">
            <h3>今日待办队列</h3>
            <span class="hint">
              按 CRITICAL › HIGH › MEDIUM › LOW 排序
              <template v-if="board.queue.total"> · 共 {{ board.queue.total }} 条</template>
            </span>
          </div>
          <div v-if="board.queue.rows.length === 0" class="gap-tip">
            {{ board.queue.gapReason || '当前没有待处置告警' }}
          </div>
          <div class="tbl-wrap">
            <table class="tbl">
              <thead>
                <tr>
                  <th>优先级</th>
                  <th>终端</th>
                  <th>告警摘要</th>
                  <th>类型</th>
                  <th>时间</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in board.queue.rows" :key="i" :class="{ p0: r.priority === 'P0' }">
                  <td>
                    <span class="pri" :class="'pri-' + r.priority.toLowerCase()">{{ r.priority }}</span>
                  </td>
                  <td class="host">{{ r.hostname }}</td>
                  <td class="title-cell" :title="r.title">{{ r.title }}</td>
                  <td class="type">{{ r.threatType }}</td>
                  <td class="time">{{ r.time }}</td>
                </tr>
                <tr v-if="board.queue.rows.length === 0">
                  <td colspan="5" class="empty-cell">队列为空</td>
                </tr>
              </tbody>
            </table>
          </div>
          <div class="card-foot">
            <router-link class="foot-link" to="/alerts">前往威胁告警逐条处置 →</router-link>
          </div>
        </div>

        <!-- 处置工作台 -->
        <div class="card">
          <div class="card-hd">
            <h3>处置工作台</h3>
            <span class="hint">聚焦队列首条告警所在终端</span>
          </div>
          <div v-if="board.workbench.dataStatus !== 'ok'" class="gap-tip">
            {{ board.workbench.gapReason || '暂无可聚焦终端' }}
          </div>
          <div v-else class="wb">
            <div class="wb-hd">
              <div class="wb-name">{{ board.workbench.hostname }}</div>
              <span class="tag" :class="board.workbench.status === 'ONLINE' ? 'r-low' : 'r-medium'">
                {{ board.workbench.status }}
              </span>
            </div>
            <div class="wb-meta">
              <span>{{ board.workbench.ip }}</span>
              <span>{{ board.workbench.osType }} {{ board.workbench.osVersion }}</span>
              <span>{{ board.workbench.department || '未登记部门' }}</span>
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
                <span class="wba-t">{{ a.title }}</span>
                <span class="wba-m">{{ a.time }}</span>
              </div>
              <div v-if="!board.workbench.recentAlerts?.length" class="gap-none">无待处置告警</div>
            </div>
            <div class="acts">
              <router-link class="act-link" :to="'/assets/' + board.workbench.agentId">查看资产详情</router-link>
              <router-link class="act-link" to="/alerts">去处置</router-link>
            </div>
          </div>
        </div>
      </section>

      <section class="row">
        <!-- 误报治理 -->
        <div class="card">
          <div class="card-hd">
            <h3>误报治理</h3>
            <span class="hint">按威胁类型看告警量 · 已忽略 {{ board.falsePositive.ignoredCount }} 条</span>
          </div>
          <div class="gap-tip">{{ board.falsePositive.gapReason }}</div>
          <div class="tbl-wrap">
            <table class="tbl">
              <thead>
                <tr>
                  <th>威胁类型</th>
                  <th class="num">告警数</th>
                  <th class="num">已忽略</th>
                  <th>判断</th>
                </tr>
              </thead>
              <tbody>
                <tr v-for="(r, i) in board.falsePositive.rows" :key="i">
                  <td>{{ r.type }}</td>
                  <td class="num">{{ r.count }}</td>
                  <td class="num">{{ r.ignored }}</td>
                  <td class="type">{{ r.verdict }}</td>
                </tr>
                <tr v-if="board.falsePositive.rows.length === 0">
                  <td colspan="4" class="empty-cell">暂无告警数据</td>
                </tr>
              </tbody>
            </table>
          </div>
        </div>

        <!-- 值班交接 -->
        <div class="card">
          <div class="card-hd">
            <h3>值班交接</h3>
            <span class="hint">按当前未闭环告警生成</span>
          </div>
          <div class="ho">
            <div v-for="(it, i) in board.handover.items" :key="i" class="ho-i">
              <div class="ho-k">{{ it.label }}</div>
              <div class="ho-v">{{ it.value }}</div>
              <div class="ho-n">{{ it.note }}</div>
            </div>
          </div>
          <div class="card-foot">
            <span class="foot-note">交接说明由值班人填写，系统只列未闭环项</span>
          </div>
        </div>
      </section>
    </template>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref } from 'vue'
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

const countItems = computed(() => {
  const counts = board.value?.workbench.counts || {}
  return Object.keys(COUNT_LABELS)
    .filter((k) => counts[k] !== undefined)
    .map((k) => ({ key: k, label: COUNT_LABELS[k], value: counts[k] }))
})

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
.board-page {
  padding: 20px 24px 32px;
  min-height: 100%;
  background: var(--bg-color);
}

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

/* ---------- 班次 ---------- */
.shift {
  display: flex;
  align-items: center;
  gap: 24px;
  padding: 16px 20px;
  border-radius: 16px;
  background: var(--card-bg);
  border: 1px solid var(--card-border);
  box-shadow: var(--shadow-soft);
  margin-bottom: 16px;
}

.sh-left {
  flex: 1;
  min-width: 0;
}

.sh-name {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 13.5px;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 8px;
}

.pulse {
  width: 7px;
  height: 7px;
  border-radius: 50%;
  background: #059669;
  box-shadow: 0 0 0 3px rgba(5, 150, 105, 0.15);
}

.sh-bar {
  height: 7px;
  border-radius: 999px;
  background: #f1f5f9;
  overflow: hidden;
  margin-bottom: 6px;
}

.sh-bar i {
  display: block;
  height: 100%;
  border-radius: 999px;
  background: linear-gradient(90deg, #4f46e5, #6366f1);
  transition: width 0.6s ease;
}

.sh-note {
  font-size: 11.5px;
  color: var(--text-light);
  font-variant-numeric: tabular-nums;
}

.sh-stats {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
}

.sh-stat {
  min-width: 86px;
  padding: 8px 12px;
  border-radius: 10px;
  background: #f8fafc;
  border: 1px solid #eef2f7;
  text-align: center;
}

.sh-stat b {
  display: block;
  font-size: 18px;
  font-weight: 700;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
  line-height: 1.2;
}

.sh-stat span {
  font-size: 11px;
  color: var(--text-muted);
}

.sh-stat.t-red b { color: #dc2626; }
.sh-stat.t-amber b { color: #b45309; }
.sh-stat.t-green b { color: #047857; }
.sh-stat.t-gray b { color: var(--text-secondary); }

/* ---------- 卡片 ---------- */
.row {
  display: grid;
  grid-template-columns: minmax(0, 1.3fr) minmax(0, 1fr);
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
  display: flex;
  flex-direction: column;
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

.card-foot {
  margin-top: auto;
  padding: 10px 16px;
  border-top: 1px solid #f1f5f9;
  background: #fcfdff;
}

.foot-link {
  font-size: 12px;
  color: var(--primary-color);
  text-decoration: none;
}

.foot-note {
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

.gap-none {
  font-size: 12px;
  color: var(--text-light);
  padding: 4px 0;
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
  padding: 8px 14px;
  border-top: 1px solid #f1f5f9;
  color: var(--text-secondary);
  vertical-align: middle;
}

.tbl .num {
  text-align: right;
  font-variant-numeric: tabular-nums;
}

.tbl tr.p0 td {
  background: #fffafa;
}

.host {
  font-weight: 600;
  color: var(--text-primary);
  white-space: nowrap;
}

.title-cell {
  max-width: 300px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.type {
  font-family: ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 11px;
  color: var(--text-muted);
}

.time {
  font-size: 11.5px;
  color: var(--text-light);
  white-space: nowrap;
  font-variant-numeric: tabular-nums;
}

.pri {
  display: inline-block;
  padding: 1px 8px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 700;
  border: 1px solid transparent;
}

.pri-p0 { color: #fff; background: #dc2626; }
.pri-p1 { color: #b45309; background: #fffbeb; border-color: #fde68a; }
.pri-p2 { color: #0369a1; background: #f0f9ff; border-color: #bae6fd; }
.pri-p3 { color: var(--text-muted); background: #f8fafc; border-color: #e2e8f0; }

.empty-cell {
  text-align: center;
  color: var(--text-light);
  padding: 20px 0 !important;
}

/* ---------- 工作台 ---------- */
.wb {
  padding: 14px 16px 16px;
}

.wb-hd {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 10px;
  margin-bottom: 4px;
}

.wb-name {
  font-size: 15px;
  font-weight: 700;
  color: var(--text-primary);
}

.wb-meta {
  display: flex;
  gap: 12px;
  flex-wrap: wrap;
  font-size: 11.5px;
  color: var(--text-light);
  margin-bottom: 12px;
}

.wb-counts {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 8px;
  margin-bottom: 14px;
}

.wc {
  padding: 8px 10px;
  border-radius: 10px;
  background: #f8fafc;
  border: 1px solid #eef2f7;
  text-align: center;
}

.wc b {
  display: block;
  font-size: 16px;
  font-weight: 700;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
  line-height: 1.25;
}

.wc span {
  font-size: 11px;
  color: var(--text-muted);
}

.wb-alerts {
  border-top: 1px dashed #e2e8f0;
  padding-top: 10px;
  margin-bottom: 12px;
}

.wb-sub {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-bottom: 6px;
}

.wba {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 4px 0;
  font-size: 12px;
  color: var(--text-secondary);
}

.wba .dot {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  flex: 0 0 6px;
}

.lv-critical { background: #dc2626; }
.lv-high { background: #ea580c; }
.lv-medium { background: #d97706; }
.lv-low { background: #65a30d; }

.wba-t {
  flex: 1;
  min-width: 0;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.wba-m {
  font-size: 11px;
  color: var(--text-light);
  font-variant-numeric: tabular-nums;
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

/* ---------- 交接 ---------- */
.ho {
  padding: 12px 16px;
}

.ho-i {
  padding: 8px 0;
  border-bottom: 1px dashed #f1f5f9;
}

.ho-i:last-child {
  border-bottom: 0;
}

.ho-k {
  font-size: 11.5px;
  color: var(--text-muted);
}

.ho-v {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
  margin: 2px 0;
}

.ho-n {
  font-size: 11.5px;
  color: var(--text-light);
}

.tag {
  display: inline-block;
  padding: 1px 7px;
  border-radius: 999px;
  font-size: 11px;
  font-weight: 600;
  border: 1px solid transparent;
}

.r-low { color: #047857; background: #ecfdf5; border-color: #a7f3d0; }
.r-medium { color: #b45309; background: #fffbeb; border-color: #fde68a; }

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

@media (max-width: 1360px) {
  .row { grid-template-columns: minmax(0, 1fr); }
  .shift { flex-direction: column; align-items: stretch; }
}
</style>
