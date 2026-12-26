<template>
  <div class="triage-board">
    <!-- ============ 头部：先回答"我该看哪条" ============ -->
    <header class="tb-head">
      <div class="tb-head-left">
        <div class="tb-title-row">
          <h2>研判队列</h2>
          <span v-if="pending" class="tb-pending">{{ pending }} 条待处置</span>
        </div>
        <p class="tb-sub">
          按优先级排序。得分只表示"该先看谁"，不代表威胁大小 —— 点开可看到分数怎么来的。
        </p>
      </div>
      <div class="tb-head-right">
        <el-button size="small" :loading="scanning" @click="onScan">刷新队列</el-button>
        <el-button size="small" type="primary" :loading="running" @click="onRun">研判一批</el-button>
      </div>
    </header>

    <!-- ============ 统计条 ============ -->
    <div v-if="statsLoaded" class="tb-stats">
      <div class="tb-stat">
        <div class="tb-stat-v">{{ agreementRate }}</div>
        <div class="tb-stat-k">一致率</div>
        <div class="tb-stat-hint">{{ agreementHint }}</div>
      </div>
      <div class="tb-stat">
        <div class="tb-stat-v">{{ escalated }}</div>
        <div class="tb-stat-k">被升级</div>
        <div class="tb-stat-hint">人选择自己动手。这个数高说明结论没让人放心</div>
      </div>
      <div class="tb-stat">
        <div class="tb-stat-v">{{ pending }}</div>
        <div class="tb-stat-k">待处置</div>
        <div class="tb-stat-hint">已研判但还没人表态</div>
      </div>
    </div>

    <!-- ============ 队列 ============ -->
    <div class="tb-list" v-loading="loading">
      <div v-if="!loading && !items.length" class="tb-empty">
        <div class="tb-empty-title">队列是空的</div>
        <p class="tb-empty-sub">
          没有任何终端达到入队条件。若你预期这里应该有内容，先点「刷新队列」触发一次扫描；
          扫描只做聚合，不调用模型。
        </p>
      </div>

      <article
        v-for="it in items"
        :key="it.id"
        class="tb-card"
        :class="[cardTone(it), { done: isDone(it), open: openedId === it.id }]"
      >
        <!-- 行：只放"决定要不要点开"的信息 -->
        <div class="tb-card-row" @click="toggle(it)">
          <div class="tb-score" :title="it.priorityBasis || '无打分依据'">
            <span class="tb-score-v">{{ it.priorityScore }}</span>
            <span class="tb-score-k">分</span>
          </div>

          <div class="tb-card-main">
            <div class="tb-card-title">
              <span class="tb-host">{{ it.hostName || it.agentId }}</span>
              <span v-if="it.riskLevel" class="tb-risk" :class="'r-' + (it.riskLevel || '').toLowerCase()">
                {{ riskLabel(it.riskLevel) }}
              </span>
              <span v-if="it.disposition && it.disposition !== 'UNREVIEWED'" class="tb-disp" :class="'d-' + it.disposition.toLowerCase()">
                {{ dispositionLabel(it.disposition) }}
              </span>
            </div>
            <div class="tb-card-sub">{{ it.subjectTitle }}</div>
            <div v-if="it.priorityBasis" class="tb-basis-inline">{{ it.priorityBasis }}</div>
          </div>

          <div class="tb-card-right">
            <!-- 结论徽标：NEED_INFO 与 TP/FP 同等重要，不能用灰色弱化 -->
            <span v-if="it.verdict" class="tb-verdict" :class="'v-' + it.verdict.toLowerCase()">
              {{ it.verdictLabel || verdictLabel(it.verdict) }}
            </span>
            <span v-else-if="it.triageStatus === 'PENDING'" class="tb-verdict v-pending">待研判</span>
            <span v-else-if="it.triageStatus === 'FAILED'" class="tb-verdict v-failed">研判失败</span>

            <div v-if="it.confidence != null" class="tb-conf">
              <div class="tb-conf-bar">
                <div class="tb-conf-fill" :class="confTone(it.confidence)" :style="{ width: it.confidence + '%' }"></div>
              </div>
              <span class="tb-conf-num">{{ it.confidence }}</span>
            </div>

            <span class="tb-caret">{{ openedId === it.id ? '收起' : '展开' }}</span>
          </div>
        </div>

        <!-- 展开区：证据、推理、动作 -->
        <div v-if="openedId === it.id" class="tb-detail">
          <div v-if="it.errorMsg" class="tb-error">
            <strong>研判失败：</strong>{{ it.errorMsg }}
            <p class="tb-error-hint">
              这是执行失败，不是"没有威胁"。两者在运维上完全不同 —— 失败需要重试或排查。
            </p>
          </div>

          <template v-else>
            <!-- 结论 -->
            <section v-if="it.conclusion" class="tb-sec">
              <div class="tb-sec-title">结论</div>
              <p class="tb-conclusion">{{ it.conclusion }}</p>
            </section>

            <!-- 置信度依据：让分数可核验 -->
            <section v-if="it.confidenceBasis" class="tb-sec">
              <div class="tb-sec-title">
                置信度 {{ it.confidence }} 分的依据
                <span class="tb-sec-note">分数由证据质量算出，不是固定值</span>
              </div>
              <ul class="tb-basis-list">
                <li v-for="(b, i) in splitBasis(it.confidenceBasis)" :key="i">{{ b }}</li>
              </ul>
            </section>

            <!-- 假设链：这是"真实推理"的可见形式 -->
            <section v-if="hypothesesOf(it).length" class="tb-sec">
              <div class="tb-sec-title">
                检验过的假设
                <span class="tb-sec-note">被否掉的假设同样是结论，能防止下一个人重复排查</span>
              </div>
              <div class="tb-hyps">
                <div v-for="(h, i) in hypothesesOf(it)" :key="i" class="tb-hyp" :class="'h-' + (h.status || '').toLowerCase()">
                  <span class="tb-hyp-badge">{{ hypLabel(h.status) }}</span>
                  <div class="tb-hyp-body">
                    <div class="tb-hyp-stmt">{{ h.statement }}</div>
                    <div v-if="h.evidence" class="tb-hyp-evid">{{ h.evidence }}</div>
                  </div>
                </div>
              </div>
            </section>

            <!-- 证据链正文 -->
            <section v-if="it.evidenceChain" class="tb-sec">
              <div class="tb-sec-title">证据链</div>
              <pre class="tb-evidence">{{ it.evidenceChain }}</pre>
            </section>

            <!-- 优先级明细 -->
            <section v-if="it.priorityBasis" class="tb-sec">
              <div class="tb-sec-title">为什么排到这个位置</div>
              <p class="tb-priority">{{ it.priorityBasis }}</p>
            </section>
          </template>

          <!-- 处置：放在最下面，看完再决定 -->
          <footer class="tb-actions">
            <template v-if="!isDone(it)">
              <el-button size="small" type="danger" plain :loading="disposing === it.id" @click="onDispose(it, 'ACCEPTED')">
                采纳判断
              </el-button>
              <el-button size="small" :loading="disposing === it.id" @click="onDispose(it, 'REJECTED')">
                驳回
              </el-button>
              <el-button size="small" type="warning" plain :loading="disposing === it.id" @click="onDispose(it, 'ESCALATED')">
                升级处理
              </el-button>
              <span class="tb-action-hint">
                升级 = 你自己去处理。若机器的结论没让你放心，就该点这个 —— 这个比例是我们判断功能有没有用的核心指标。
              </span>
            </template>
            <div v-else class="tb-done-note">
              已由 {{ it.dispositionBy || '未知用户' }} 于
              {{ formatTime(it.dispositionAt) }} 处置为「{{ dispositionLabel(it.disposition) }}」
              <span v-if="it.dispositionNote">，备注：{{ it.dispositionNote }}</span>
            </div>
          </footer>
        </div>
      </article>
    </div>

    <div v-if="total > pageSize" class="tb-pager">
      <el-pagination
        layout="prev, pager, next"
        :current-page="page"
        :page-size="pageSize"
        :total="total"
        @current-change="onPage"
      />
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onMounted, ref, watch } from 'vue'
import { notify } from '@/components/feedback/toastStore'
import {
  getTriageQueue,
  getTriageStats,
  disposeTriage,
  triggerTriageScan,
  triggerTriageRun,
  type TriageItemVo,
} from '../../api/insight'

const items = ref<TriageItemVo[]>([])
const loading = ref(false)
const scanning = ref(false)
const running = ref(false)
const disposing = ref<string | null>(null)
const openedId = ref<string | null>(null)
const pending = ref(0)

/** 把待办数上报给外层 Tab 徽标：人在问答视图里也能看到"队列里还有 N 条没看" */
const emit = defineEmits<{ pending: [n: number] }>()
watch(pending, (v) => emit('pending', v))
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)

const escalated = ref(0)
const agreement = ref<Record<string, any>>({})
const statsLoaded = ref(false)

/** 一致率：分母排除"升级"（那不是对结论表态），没数据时显示 "—" 而不是 0% */
const agreementRate = computed(() => {
  const a = Number(agreement.value?.agreed || 0)
  const d = Number(agreement.value?.disagreed || 0)
  const t = a + d
  if (!t) return '—'
  return Math.round((a / t) * 100) + '%'
})

const agreementHint = computed(() => {
  const a = Number(agreement.value?.agreed || 0)
  const d = Number(agreement.value?.disagreed || 0)
  const t = a + d
  if (!t) return '还没有人表态，无法计算'
  return `近 30 天人表过态 ${t} 条，其中 ${a} 条与机器一致`
})

async function load() {
  loading.value = true
  try {
    const res: any = await getTriageQueue({ page: page.value, size: pageSize.value })
    const d = res?.data ?? res
    items.value = d?.records ?? []
    total.value = d?.total ?? items.value.length
    pending.value = d?.pending ?? 0
  } catch (e: any) {
    notify.error(e?.message || '加载研判队列失败')
  } finally {
    loading.value = false
  }
}

async function loadStats() {
  try {
    const res: any = await getTriageStats(30)
    const d = res?.data ?? res
    agreement.value = d?.agreement ?? {}
    escalated.value = Number(d?.escalated ?? 0)
    statsLoaded.value = true
  } catch {
    // 统计失败不影响主流程：队列本身还能用
    statsLoaded.value = false
  }
}

async function onScan() {
  scanning.value = true
  // 扫描要遍历所有终端再算分，实测十几秒：占位 → 同卡变结果
  const key = notify.progress('正在扫描终端并计算研判分…', '完成后自动入队')
  try {
    const res: any = await triggerTriageScan()
    const n = (res?.data ?? res)?.scanned ?? 0
    notify.settle(key, 'success', n > 0 ? `扫描完成，入队/更新 ${n} 条` : '扫描完成，没有新的终端需要入队')
    await load()
    await loadStats()
  } catch (e: any) {
    notify.settle(key, 'error', '扫描失败', e?.message || undefined)
  } finally {
    scanning.value = false
  }
}

async function onRun() {
  running.value = true
  const key = notify.progress('正在逐条研判…', '这一步会调用模型，慢的时候要几十秒')
  try {
    const res: any = await triggerTriageRun()
    const n = (res?.data ?? res)?.triaged ?? 0
    notify.settle(key, 'success', n > 0 ? `已研判 ${n} 条` : '没有待研判的项（可能队列里都已研判过）')
    await load()
  } catch (e: any) {
    notify.settle(key, 'error', '研判失败', e?.message || undefined)
  } finally {
    running.value = false
  }
}

async function onDispose(it: TriageItemVo, disposition: string) {
  disposing.value = it.id
  try {
    await disposeTriage(it.id, { disposition })
    // 按约定：处置后留在原位并置灰，不把它从列表里拿走 ——
    // 人需要看到"我刚才处理了这几条"，否则会怀疑自己点没点成功。
    it.disposition = disposition
    it.dispositionAt = new Date().toISOString()
    pending.value = Math.max(0, pending.value - 1)
    notify.success('已记录处置')
    await loadStats()
  } catch (e: any) {
    notify.error(e?.message || '处置失败')
  } finally {
    disposing.value = null
  }
}

function toggle(it: TriageItemVo) {
  openedId.value = openedId.value === it.id ? null : it.id
}

function onPage(p: number) {
  page.value = p
  load()
}

// ============ 展示映射 ============

function isDone(it: TriageItemVo) {
  return it.disposition && it.disposition !== 'UNREVIEWED'
}

function cardTone(it: TriageItemVo) {
  if (it.triageStatus === 'FAILED') return 'tone-failed'
  if (it.verdict === 'TRUE_POSITIVE') return 'tone-tp'
  if (it.verdict === 'NEED_INFO') return 'tone-need'
  if (it.verdict === 'FALSE_POSITIVE') return 'tone-fp'
  return 'tone-idle'
}

function riskLabel(v?: string) {
  return ({ CRITICAL: '紧急', HIGH: '高', MEDIUM: '中', LOW: '低' } as Record<string, string>)[v || ''] || v || ''
}

function verdictLabel(v?: string) {
  return ({
    TRUE_POSITIVE: '确认威胁',
    FALSE_POSITIVE: '确认误报',
    NEED_INFO: '证据不足',
  } as Record<string, string>)[v || ''] || v || ''
}

function dispositionLabel(v?: string) {
  return ({
    ACCEPTED: '已采纳',
    REJECTED: '已驳回',
    ESCALATED: '已升级',
    AUTO_CLOSED: '自动关闭',
    UNREVIEWED: '待处置',
  } as Record<string, string>)[v || ''] || v || ''
}

function hypLabel(s?: string) {
  return ({ SUPPORTED: '成立', REFUTED: '已排除', UNVERIFIABLE: '无法验证' } as Record<string, string>)[s || ''] || s || ''
}

function confTone(v: number) {
  if (v >= 75) return 'c-high'
  if (v >= 50) return 'c-mid'
  return 'c-low'
}

function splitBasis(s: string) {
  return (s || '').split(/[；;]/).map((x) => x.trim()).filter(Boolean)
}

/** hypotheses 后端存的是 JSON 字符串；解析失败不能让整块崩掉 */
function hypothesesOf(it: TriageItemVo): any[] {
  if (!it.hypotheses) return []
  try {
    const v = JSON.parse(it.hypotheses)
    return Array.isArray(v) ? v : []
  } catch {
    return []
  }
}

function formatTime(t?: string) {
  if (!t) return '刚刚'
  try {
    return new Date(t).toLocaleString('zh-CN', { hour12: false })
  } catch {
    return t
  }
}

onMounted(() => {
  load()
  loadStats()
})
</script>

<style scoped>
.triage-board {
  padding: 18px 22px 40px;
  overflow-y: auto;
  height: 100%;
  background: #FBFCFE;
}

/* ---------- 头部 ---------- */
.tb-head {
  display: flex;
  align-items: flex-start;
  justify-content: space-between;
  gap: 16px;
  margin-bottom: 16px;
}

.tb-title-row {
  display: flex;
  align-items: center;
  gap: 10px;
}

.tb-title-row h2 {
  margin: 0;
  font-size: 18px;
  font-weight: 700;
  color: var(--text-primary);
  letter-spacing: -0.01em;
}

.tb-pending {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--tone-amber);
  background: var(--tone-amber-soft);
  border: 1px solid var(--tone-amber-line);
  border-radius: 999px;
  padding: 2px 9px;
}

.tb-sub {
  margin: 6px 0 0;
  font-size: 12px;
  color: var(--text-muted);
  max-width: 640px;
  line-height: 1.6;
}

.tb-head-right {
  display: flex;
  gap: 8px;
  flex-shrink: 0;
}

/* ---------- 统计 ---------- */
.tb-stats {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
  margin-bottom: 18px;
}

.tb-stat {
  background: #fff;
  border: 1px solid var(--tone-slate-line);
  border-radius: var(--radius-md);
  padding: 13px 16px;
}

.tb-stat-v {
  font-size: 22px;
  font-weight: 700;
  color: var(--text-primary);
  line-height: 1.2;
}

.tb-stat-k {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-secondary);
  margin-top: 2px;
}

.tb-stat-hint {
  font-size: 11px;
  color: var(--text-light);
  margin-top: 5px;
  line-height: 1.5;
}

/* ---------- 队列 ---------- */
.tb-list {
  display: flex;
  flex-direction: column;
  gap: 10px;
  min-height: 120px;
}

.tb-empty {
  text-align: center;
  padding: 48px 20px;
  background: #fff;
  border: 1px dashed var(--tone-slate-line);
  border-radius: var(--radius-md);
}

.tb-empty-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--text-secondary);
}

.tb-empty-sub {
  font-size: 12px;
  color: var(--text-muted);
  margin: 8px auto 0;
  max-width: 460px;
  line-height: 1.7;
}

.tb-card {
  background: #fff;
  border: 1px solid var(--tone-slate-line);
  border-radius: var(--radius-md);
  transition: box-shadow 0.15s, border-color 0.15s;
  border-left-width: 3px;
}

.tb-card:hover {
  box-shadow: 0 4px 16px -6px rgba(15, 23, 42, 0.1);
}

/* 左侧色条表示结论类型，而不是"危险/安全"——NEED_INFO 是独立一档，不能和误报用同一个颜色 */
.tb-card.tone-tp { border-left-color: var(--tone-red); }
.tb-card.tone-need { border-left-color: var(--tone-amber); }
.tb-card.tone-fp { border-left-color: var(--tone-green); }
.tb-card.tone-failed { border-left-color: var(--tone-slate); }
.tb-card.tone-idle { border-left-color: var(--tone-indigo); }

/* 已处置：置灰但留在原位 */
.tb-card.done {
  opacity: 0.55;
  background: #FAFBFC;
}

.tb-card.done:hover {
  opacity: 0.8;
}

.tb-card.open {
  border-color: var(--tone-indigo-line);
  box-shadow: 0 6px 20px -8px rgba(79, 70, 229, 0.18);
}

.tb-card-row {
  display: flex;
  align-items: center;
  gap: 14px;
  padding: 13px 16px;
  cursor: pointer;
}

/* 分数：一眼看出先后 */
.tb-score {
  flex-shrink: 0;
  width: 46px;
  text-align: center;
  line-height: 1.1;
}

.tb-score-v {
  display: block;
  font-size: 20px;
  font-weight: 800;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}

.tb-score-k {
  font-size: 10px;
  color: var(--text-light);
}

.tb-card-main {
  flex: 1;
  min-width: 0;
}

.tb-card-title {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.tb-host {
  font-size: 13.5px;
  font-weight: 700;
  color: var(--text-primary);
}

.tb-risk {
  font-size: 11px;
  font-weight: 700;
  padding: 1px 7px;
  border-radius: 999px;
  border: 1px solid transparent;
}

.tb-risk.r-critical { color: #B91C1C; background: var(--tone-red-soft); border-color: var(--tone-red-line); }
.tb-risk.r-high { color: #B45309; background: var(--tone-amber-soft); border-color: var(--tone-amber-line); }
.tb-risk.r-medium { color: #4338CA; background: var(--tone-indigo-soft); border-color: var(--tone-indigo-line); }
.tb-risk.r-low { color: var(--text-muted); background: #F1F5F9; border-color: #E2E8F0; }

.tb-disp {
  font-size: 11px;
  font-weight: 700;
  padding: 1px 7px;
  border-radius: 999px;
  background: #F1F5F9;
  color: var(--text-muted);
  border: 1px solid #E2E8F0;
}

.tb-disp.d-accepted { background: var(--tone-red-soft); color: #B91C1C; border-color: var(--tone-red-line); }
.tb-disp.d-rejected { background: var(--tone-green-soft); color: #047857; border-color: var(--tone-green-line); }
.tb-disp.d-escalated { background: var(--tone-amber-soft); color: #B45309; border-color: var(--tone-amber-line); }
.tb-disp.d-auto_closed { background: #F1F5F9; color: var(--text-muted); }

.tb-card-sub {
  font-size: 12px;
  color: var(--text-secondary);
  margin-top: 3px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tb-basis-inline {
  font-size: 11px;
  color: var(--text-light);
  margin-top: 3px;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.tb-card-right {
  display: flex;
  align-items: center;
  gap: 12px;
  flex-shrink: 0;
}

.tb-verdict {
  font-size: 11.5px;
  font-weight: 700;
  padding: 3px 9px;
  border-radius: 999px;
  border: 1px solid transparent;
  white-space: nowrap;
}

/* 三档结论用三种颜色：确认威胁红、证据不足琥珀、误报绿。
   刻意不让 NEED_INFO 显得比误报"差" —— 它只是一个诚实的状态。 */
.tb-verdict.v-true_positive { color: #B91C1C; background: var(--tone-red-soft); border-color: var(--tone-red-line); }
.tb-verdict.v-false_positive { color: #047857; background: var(--tone-green-soft); border-color: var(--tone-green-line); }
.tb-verdict.v-need_info { color: #B45309; background: var(--tone-amber-soft); border-color: var(--tone-amber-line); }
.tb-verdict.v-pending { color: var(--text-muted); background: #F1F5F9; border-color: #E2E8F0; }
.tb-verdict.v-failed { color: #B91C1C; background: #FEF2F2; border-color: #FECACA; }

.tb-conf {
  display: flex;
  align-items: center;
  gap: 6px;
}

.tb-conf-bar {
  width: 54px;
  height: 5px;
  border-radius: 999px;
  background: #EEF2F7;
  overflow: hidden;
}

.tb-conf-fill {
  height: 100%;
  border-radius: 999px;
}

.tb-conf-fill.c-high { background: var(--tone-indigo); }
.tb-conf-fill.c-mid { background: var(--tone-amber); }
.tb-conf-fill.c-low { background: var(--tone-slate); }

.tb-conf-num {
  font-size: 11.5px;
  font-weight: 700;
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
  width: 22px;
}

.tb-caret {
  font-size: 11.5px;
  color: var(--tone-indigo);
  font-weight: 600;
  white-space: nowrap;
}

/* ---------- 展开区 ---------- */
.tb-detail {
  border-top: 1px solid var(--tone-slate-line);
  padding: 14px 16px 16px;
}

.tb-error {
  background: var(--tone-red-soft);
  border: 1px solid var(--tone-red-line);
  border-radius: var(--radius-sm);
  padding: 10px 12px;
  font-size: 12px;
  color: #B91C1C;
}

.tb-error-hint {
  margin: 6px 0 0;
  font-size: 11px;
  color: #9F1239;
  opacity: 0.8;
}

.tb-sec + .tb-sec {
  margin-top: 16px;
}

.tb-sec-title {
  font-size: 12px;
  font-weight: 700;
  color: var(--text-secondary);
  margin-bottom: 7px;
  display: flex;
  align-items: baseline;
  gap: 8px;
  flex-wrap: wrap;
}

.tb-sec-note {
  font-size: 11px;
  font-weight: 400;
  color: var(--text-light);
}

.tb-conclusion {
  margin: 0;
  font-size: 13px;
  line-height: 1.75;
  color: var(--text-primary);
  background: #F8FAFC;
  border-radius: var(--radius-sm);
  padding: 10px 12px;
}

.tb-basis-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  color: var(--text-secondary);
  line-height: 1.9;
}

.tb-hyps {
  display: flex;
  flex-direction: column;
  gap: 7px;
}

.tb-hyp {
  display: flex;
  gap: 9px;
  align-items: flex-start;
  padding: 9px 11px;
  border-radius: var(--radius-sm);
  border: 1px solid var(--tone-slate-line);
  background: #FCFDFF;
}

.tb-hyp-badge {
  flex-shrink: 0;
  font-size: 10.5px;
  font-weight: 700;
  padding: 1px 7px;
  border-radius: 999px;
  margin-top: 1px;
}

.tb-hyp.h-supported { border-color: var(--tone-red-line); background: var(--tone-red-soft); }
.tb-hyp.h-supported .tb-hyp-badge { background: #FEE2E2; color: #B91C1C; }
.tb-hyp.h-refuted { border-color: var(--tone-green-line); background: var(--tone-green-soft); }
.tb-hyp.h-refuted .tb-hyp-badge { background: #D1FAE5; color: #047857; }
.tb-hyp.h-unverifiable { border-color: var(--tone-amber-line); background: var(--tone-amber-soft); }
.tb-hyp.h-unverifiable .tb-hyp-badge { background: #FEF3C7; color: #B45309; }

.tb-hyp-stmt {
  font-size: 12.5px;
  color: var(--text-primary);
  line-height: 1.6;
}

.tb-hyp-evid {
  font-size: 11.5px;
  color: var(--text-muted);
  margin-top: 3px;
  line-height: 1.6;
}

.tb-evidence {
  margin: 0;
  font-size: 12px;
  line-height: 1.8;
  color: var(--text-secondary);
  white-space: pre-wrap;
  word-break: break-word;
  background: #F8FAFC;
  border-radius: var(--radius-sm);
  padding: 11px 13px;
  max-height: 340px;
  overflow-y: auto;
  font-family: inherit;
}

.tb-priority {
  margin: 0;
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.8;
}

.tb-actions {
  margin-top: 18px;
  padding-top: 13px;
  border-top: 1px dashed var(--tone-slate-line);
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
}

.tb-action-hint {
  font-size: 11px;
  color: var(--text-light);
  line-height: 1.5;
  flex: 1;
  min-width: 200px;
}

.tb-done-note {
  font-size: 12px;
  color: var(--text-muted);
  line-height: 1.7;
}

.tb-pager {
  display: flex;
  justify-content: center;
  margin-top: 18px;
}
</style>
