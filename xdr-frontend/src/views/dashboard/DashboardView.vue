<template>
  <div class="page-main">
    <!--
      取数失败常驻提示。
      不用 el-alert 而自己写一行：这一条只在故障时出现，出现时页面顶部已经有网格背景，
      el-alert 的圆角与阴影会显得像另一套设计。这里跟随卡片语言，但不抢视觉。
      role="alert" 让读屏软件在出现时立刻播报，键盘用户也能看到。
    -->
    <div v-if="loadError" class="dashboard-load-error" role="alert">
      <el-icon><WarningFilled /></el-icon>
      <span class="load-error-text">
        以下数据未取到：<strong>{{ loadError }}</strong
        >，卡片数值可能偏小或不准确。
      </span>
      <el-button link type="primary" size="small" @click="fetchData">重试</el-button>
    </div>

    <!-- Hero Stats Row (Elite Floating Cards with Mesh Background) -->
    <div class="hero-header-mesh">
      <div class="mesh-overlay"></div>
      <div class="hero-stats-row">
        <div 
          v-for="(card, index) in statCards" 
          :key="index"
          class="bento-card hero-card entrance-stagger"
          :style="{ '--delay': index * 0.1 + 's' }"
        >
          <div class="hero-card-inner">
            <div class="stat-icon-wrapper" :style="{ backgroundColor: card.bgColor }">
              <el-icon size="24" :color="card.color"><component :is="card.icon" /></el-icon>
            </div>
            <div class="stat-info">
              <span class="stat-label">{{ card.label }}</span>
              <div class="stat-value-group">
                <span class="stat-value">{{ card.value.toLocaleString() }}</span>
                <div v-if="card.trend" class="stat-trend" :class="card.trend > 0 ? 'up' : 'down'">
                  <el-icon><CaretTop v-if="card.trend > 0" /><CaretBottom v-else /></el-icon>
                  {{ Math.abs(card.trend) }}%
                </div>
              </div>
            </div>
          </div>
          <div class="card-bg-glow" :style="{ background: `radial-gradient(circle at 70% 30%, ${card.color}15, transparent 70%)` }"></div>
        </div>
      </div>
    </div>

    <!-- Main Bento Grid -->
    <div class="bento-grid elite-grid">
      <!-- 1. 单位风险排名（监管视角） -->
      <div class="bento-card span-3 row-2 threat-map-card entrance-stagger" style="--delay: 0.4s">
        <div class="card-header-elite">
          <div class="title-with-dot">
            <span class="pulse-dot"></span>
            <h3>单位风险排名</h3>
          </div>
          <div class="header-actions">
            <el-radio-group v-model="trendDuration" size="small" class="elite-radio">
              <el-radio-button value="7d">7D</el-radio-button>
              <el-radio-button value="30d">30D</el-radio-button>
            </el-radio-group>
          </div>
        </div>
        <div ref="trendChartRef" class="chart-viewport"></div>
        <!-- 有数据才画图；否则给出明确空态，不留一张空坐标系 -->
        <div v-if="!unitRank.length && !loadingUnit" class="chart-empty-hint">
          暂无单位维度的告警数据。终端登记所属单位后，此处自动按单位聚合。
        </div>
        <div v-if="loadingUnit" class="chart-empty-hint">正在汇总各单位风险…</div>
      </div>

      <!-- 2. Risk Level Distribution -->
      <div class="bento-card span-1 row-1 risk-distribution-card entrance-stagger" style="--delay: 0.5s">
        <div class="card-header-elite">
          <h3>资产风险等级分布</h3>
        </div>
        <div ref="levelChartRef" class="chart-viewport-small"></div>
      </div>

      <!-- 3. Compliance Health -->
      <div class="bento-card span-1 row-1 compliance-card entrance-stagger" style="--delay: 0.6s">
        <div class="card-header-elite">
          <h3>合规健康度中心</h3>
        </div>
        <div class="circular-progress-group">
          <!-- 数据来自管理视图同一份合规统计；无覆盖时显示占位而不是编造一个 94% -->
          <el-progress 
            v-if="complianceRate !== null"
            type="dashboard" 
            :percentage="complianceRate" 
            :color="complianceColor"
            :width="120"
            :stroke-width="10"
          >
            <template #default="{ percentage }">
              <div class="progress-label">
                <span class="percentage">{{ percentage }}%</span>
                <span class="label">{{ complianceLabel }}</span>
              </div>
            </template>
          </el-progress>
          <div v-else class="compliance-empty">
            <span class="compliance-empty-value">—</span>
            <span class="compliance-empty-label">{{ complianceGap || '暂无合规检查数据' }}</span>
          </div>
        </div>
      </div>

      <!-- 4. Recent Alerts Table -->
      <div class="bento-card span-4 row-1 alerts-table-card entrance-stagger" style="--delay: 0.7s">
        <div class="card-header-elite border-header">
          <h3>优先处置任务流</h3>
          <el-button link type="primary" class="view-all-btn" @click="$router.push('/threat/alerts')">
            管理情报详情 <el-icon><ArrowRight /></el-icon>
          </el-button>
        </div>
        <el-table :data="recentAlerts" style="width: 100%" class="elite-table no-padding">
          <el-table-column prop="title" label="威胁描述" min-width="300" />
          <el-table-column prop="level" label="严重程度" width="140">
            <template #default="{ row }">
              <div class="status-pill" :class="row.level.toLowerCase()">
                <span class="status-dot" :class="row.level.toLowerCase()"></span>
                {{ translateLevel(row.level) }}
              </div>
            </template>
          </el-table-column>
          <el-table-column prop="createdAt" label="检测时间" width="200" />
        </el-table>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, computed, onMounted, markRaw, onUnmounted } from 'vue'
import * as echarts from 'echarts'
import { 
  Monitor, Warning, Platform, CircleCheck, 
  CaretTop, CaretBottom, ArrowRight, WarningFilled
} from '@element-plus/icons-vue'
import { getAssetStats } from '@/api/asset'
import { getAlertStats, getAlerts, getAlertRankByUnit } from '@/api/alert'
import { getManageBoard } from '@/api/board'

const trendChartRef = ref<HTMLElement>()
const levelChartRef = ref<HTMLElement>()
const recentAlerts = ref<any[]>([])
const trendDuration = ref('7d')
/** 单位维度风险排名，替代原来的"全球威胁情报态势"装饰图 */
const unitRank = ref<any[]>([])
const loadingUnit = ref(false)

/**
 * 合规健康度。null 表示"没有数据"，与"0%"必须区分开：
 * 0% 是"检查了但全不合格"，需要立刻处置；null 是"还没跑检查"，
 * 两者混同会让值班人员误判。所以这里用 null 而不是 0 做空态。
 */
const complianceRate = ref<number | null>(null)
const complianceGap = ref('')

/**
 * 取数失败的数据块名（逗号分隔），空串表示全部成功。
 *
 * <p>只靠 toast 是不够的：toast 几秒后自己消失，用户一刷新或晚一步进来就再也看不到，
 * 而"卡片数字是 0"这个状态会一直留在页面上误导人。所以同时留一个**常驻**的横幅，
 * 直到下次拉取成功才清掉。
 */
const loadError = ref('')

/**
 * 达标率配色按处置语义分档，不用渐变色：
 * 90 以上是"可接受"，70-89 是"要盯"，70 以下是"必须上报"。
 * 阈值与合规页的风险口径保持一致，避免同一份数据在两处呈现不同结论。
 */
const complianceColor = computed(() => {
  const r = complianceRate.value
  if (r === null) return '#94A3B8'
  if (r >= 90) return '#10B981'
  if (r >= 70) return '#F59E0B'
  return '#EF4444'
})

const complianceLabel = computed(() => {
  const r = complianceRate.value
  if (r === null) return '暂无数据'
  if (r >= 90) return '健康'
  if (r >= 70) return '预警'
  return '风险'
})

let charts: echarts.ECharts[] = []
// 单独持有两个图表的实例，fetchData 拿到数据后原地更新
let trendChart: echarts.ECharts | null = null
let levelChart: echarts.ECharts | null = null

// trend 为 null 表示服务端未提供环比数据；不要填假数字，否则会误导判断态势走向
const statCards = ref([
  { label: '资产总数', value: 0, icon: markRaw(Platform), color: '#3B82F6', bgColor: '#EEF2FF', trend: null as number | null },
  { label: '在线防御', value: 0, icon: markRaw(CircleCheck), color: '#10B981', bgColor: '#ECFDF5', trend: null as number | null },
  { label: '待处理威胁', value: 0, icon: markRaw(Warning), color: '#EF4444', bgColor: '#FEF2F2', trend: null as number | null },
  { label: '情报事件流', value: 0, icon: markRaw(Monitor), color: '#F59E0B', bgColor: '#FFFBEB', trend: null as number | null },
])

function translateLevel(level: string) {
  const map: any = { 'CRITICAL': '紧急', 'HIGH': '高危', 'MEDIUM': '中危', 'LOW': '低危' }
  return map[level] || level
}

onMounted(async () => {
  // 先建图再取数：图表实例必须在 update 之前存在，否则首批数据会丢
  initTrendChart()
  initLevelChart()
  window.addEventListener('resize', handleResize)
  await fetchData()
})

onUnmounted(() => {
  window.removeEventListener('resize', handleResize)
  charts.forEach(c => c.dispose())
})

function handleResize() {
  charts.forEach(c => c.resize())
}

/**
 * 首屏数据拉取。
 *
 * <h3>为什么每个 catch 都要留下痕迹</h3>
 * 这里原来是一片 `catch { /* empty *\/ }`：接口挂了不发任何提示，卡片上的数字就停在 0，
 * 和"系统里确实没有资产"在界面上**一模一样**。运维看到"资产总数 0"会去查资产录入，
 * 而真实原因是接口 500——排查方向被彻底带偏。这属于"界面在演戏"的一种，
 * 比直接报错更难发现，因为它连红字都没有。
 *
 * <p>所以这里改成：失败时收集失败项，全部跑完再一次性提示。
 * 不逐条弹提示是刻意的——首屏并发 5 个请求，后端整体不可用时会同时失败 3、4 个，
 * 连弹四个 toast 只会把页面糊住，用户反而看不到真正想看的那个。
 *
 * <p>但**不要**把"失败"伪装成"没数据"：失败的卡片不进 statCards 的 0，
 * 而是保留上一轮的值（首轮就是 0），并在提示里明确说是哪一块没取到。
 */
async function fetchData() {
  const failed: string[] = []

  try {
    const assetRes: any = await getAssetStats()
    statCards.value[0]!.value = assetRes.data?.total ?? 0
    statCards.value[1]!.value = assetRes.data?.online ?? 0
  } catch {
    failed.push('资产统计')
  }

  try {
    const alertRes: any = await getAlertStats()
    statCards.value[2]!.value = alertRes.data?.new ?? 0
    statCards.value[3]!.value = alertRes.data?.total ?? 0
    updateTrendChart(alertRes.data?.trend7d || [])
    updateLevelChart(alertRes.data?.byLevel || [])
  } catch {
    failed.push('告警统计')
  }

  try {
    const alertListRes: any = await getAlerts({ page: 1, size: 5 })
    recentAlerts.value = alertListRes.data?.records ?? []
  } catch {
    failed.push('处置任务流')
  }

  // 单位风险排名：监管视角的核心图，来自告警表按一级单位聚合
  loadingUnit.value = true
  try {
    const rankRes: any = await getAlertRankByUnit()
    unitRank.value = rankRes.data ?? []
    updateTrendChart(unitRank.value)
  } catch {
    unitRank.value = []
    // 这里必须与"排名为空"分开：空数组是"没有数据"，提示"加载失败"才是故障。
    // 混在一起的话，图上那句"暂无单位维度的告警数据"会变成一句谎话。
    failed.push('单位风险排名')
  } finally {
    loadingUnit.value = false
  }

  // 合规健康度取自管理视图同一份统计，避免概览与看板各算一套导致数字对不上。
  // 该接口要遍历资产逐机问合规结果，比其他接口慢，放在最后不阻塞首屏。
  try {
    const boardRes: any = await getManageBoard()
    const c = boardRes.data?.compliance
    // rate 为 null 有两种成因（无检查结果 / 全部为 WARNING），都交由 gapReason 说明
    complianceRate.value = typeof c?.rate === 'number' ? Math.round(c.rate) : null
    complianceGap.value = c?.gapReason || c?.rateNote || ''
  } catch {
    complianceRate.value = null
    complianceGap.value = '合规数据获取失败，请稍后刷新'
    failed.push('合规健康度')
  }

  if (failed.length) {
    loadError.value = failed.join('、')
    /*
      这里**不再额外弹 toast**。
      axios 响应拦截器（api/request.ts 的 errorTip）已经在每个失败请求上弹过
      "网络错误/具体后端 message"了。再弹一条"以下数据加载失败"只会造成两件事：
        ① 同一件事说两遍，用户不知道哪条才是重点；
        ② 首屏 5 个请求同时失败时会叠出 6 张卡片，把页面糊住。
      横幅是常驻的、会一直留到下次成功，比 toast 更适合表达"某个数据块当前不可用"
      这种**持续状态**——toast 一闪而过，用户晚一步进来就看不到。
    */
  } else {
    loadError.value = ''
  }
}

function initTrendChart() {
  if (!trendChartRef.value) return
  const chart = echarts.init(trendChartRef.value)
  charts.push(chart)
  trendChart = chart

  // 横向条形：单位名较长，横排比竖排更易读，也便于按风险从高到低排序
  chart.setOption({
    tooltip: {
      trigger: 'axis',
      axisPointer: { type: 'shadow' },
      backgroundColor: 'rgba(255, 255, 255, 0.95)',
      borderWidth: 0,
      textStyle: { color: '#0F172A', fontWeight: 600 },
      extraCssText: 'box-shadow: 0 10px 30px rgba(0,0,0,0.1); border-radius: 8px;'
    },
    legend: {
      top: 0,
      right: 0,
      icon: 'circle',
      itemWidth: 8,
      itemHeight: 8,
      textStyle: { color: '#64748B', fontSize: 12, fontWeight: 500 }
    },
    grid: { left: 8, right: 24, bottom: 8, top: 40, containLabel: true },
    xAxis: {
      type: 'value',
      axisLine: { show: false },
      axisTick: { show: false },
      splitLine: { lineStyle: { color: '#F1F5F9', type: 'dashed' } },
      axisLabel: { color: '#64748B', fontSize: 12 }
    },
    yAxis: {
      type: 'category',
      data: [],
      axisLine: { show: false },
      axisTick: { show: false },
      axisLabel: {
        color: '#475569',
        fontSize: 12,
        fontWeight: 500,
        width: 120,
        overflow: 'truncate'
      }
    },
    series: [
      {
        name: '高危及以上',
        type: 'bar',
        stack: 'risk',
        barWidth: 14,
        itemStyle: { color: '#EF4444', borderRadius: [0, 0, 0, 0] },
        data: []
      },
      {
        name: '其他告警',
        type: 'bar',
        stack: 'risk',
        barWidth: 14,
        itemStyle: { color: '#C7D2FE', borderRadius: [0, 4, 4, 0] },
        data: []
      }
    ]
  })
}

function initLevelChart() {
  if (!levelChartRef.value) return
  const chart = echarts.init(levelChartRef.value)
  charts.push(chart)
  levelChart = chart
  
  chart.setOption({
    tooltip: { trigger: 'item' },
    legend: { bottom: '0', icon: 'circle', textStyle: { color: '#64748B', fontWeight: 500 } },
    series: [{
      type: 'pie',
      radius: ['50%', '75%'],
      center: ['50%', '40%'],
      avoidLabelOverlap: false,
      itemStyle: { borderRadius: 10, borderColor: '#fff', borderWidth: 4 },
      label: { show: false },
      data: []
    }]
  })
}

/**
 * 更新单位风险排名。
 *
 * 后端返回 {unitName,total,pending,severe}，已按 severe 降序。
 * 这里把 total 拆成"高危及以上"与"其他"两段堆叠：
 * 只看总数会把"10 条低危"和"10 条紧急"混为一谈，监管视角必须突出严重程度。
 */
function updateTrendChart(rank: any[]) {
  if (!trendChart) return
  const rows = (rank || []).slice(0, 10)
  // ECharts 的 category 轴从下往上画，反转让第一名落在最上方
  const units = rows.map(r => String(r.unitName || '未登记')).reverse()
  const severe = rows.map(r => Number(r.severe) || 0).reverse()
  const other = rows.map(r => Math.max(0, (Number(r.total) || 0) - (Number(r.severe) || 0))).reverse()

  trendChart.setOption({
    yAxis: { data: units },
    series: [{ data: severe }, { data: other }]
  })
}

const LEVEL_META: Record<string, [string, string]> = {
  CRITICAL: ['紧急 (Critical)', '#EF4444'],
  HIGH: ['高危 (High)', '#F59E0B'],
  MEDIUM: ['中危 (Medium)', '#3B82F6'],
  LOW: ['低危 (Low)', '#64748B']
}

function updateLevelChart(byLevel: any[]) {
  if (!levelChart) return

  const data: any[] = []
  for (const level of Object.keys(LEVEL_META)) {
    const meta = LEVEL_META[level]
    if (!meta) continue
    const hit = (byLevel || []).find(b => String(b.level).toUpperCase() === level)
    const value = hit ? Number(hit.count) || 0 : 0
    if (value > 0) {
      data.push({ value, name: meta[0], itemStyle: { color: meta[1] } })
    }
  }

  levelChart.setOption({
    series: [{
      data: data.length ? data : [{ value: 1, name: '暂无告警', itemStyle: { color: '#E2E8F0' } }]
    }]
  })
}
</script>

<style scoped>
/*
  取数失败横幅。
  用琥珀色而不是红色：红色在这个页面已经被"待处理威胁""高危"这些业务语义占用了，
  再拿它表示"某个接口没取到数据"会让运维以为出了安全事故。
  background 用极浅底 + 左侧竖条，是为了不抢上方统计卡片的注意力。
*/
.dashboard-load-error {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 10px 14px;
  margin-bottom: var(--space-md, 16px);
  border-radius: 10px;
  border-left: 3px solid #F59E0B;
  background: #FFFBEB;
  color: #92400E;
  font-size: 13px;
  line-height: 1.5;
}

.dashboard-load-error .load-error-text {
  flex: 1;
}

.dashboard-load-error strong {
  font-weight: 600;
}

.hero-header-mesh {
  position: relative;
  background: linear-gradient(135deg, #F8FAFC 0%, #F1F5F9 100%);
  border-radius: 40px;
  padding: 40px;
  margin-bottom: var(--space-xl);
  overflow: hidden;
  border: 1px solid rgba(226, 232, 240, 0.4);
}

.mesh-overlay {
  position: absolute;
  inset: 0;
  background-image: 
    radial-gradient(at 0% 0%, rgba(79, 70, 229, 0.08) 0, transparent 50%), 
    radial-gradient(at 50% 0%, rgba(59, 130, 246, 0.06) 0, transparent 50%), 
    radial-gradient(at 100% 0%, rgba(16, 185, 129, 0.05) 0, transparent 50%);
  filter: blur(40px);
  opacity: 0.6;
}

.hero-stats-row {
  display: grid;
  grid-template-columns: repeat(4, 1fr);
  gap: var(--space-lg);
  position: relative;
  z-index: 1;
}

.hero-card {
  padding: 32px;
  border-radius: 28px;
  border: 1px solid rgba(255, 255, 255, 0.5);
  background: rgba(255, 255, 255, 0.6);
  backdrop-filter: blur(10px);
}

.entrance-stagger {
  opacity: 0;
  transform: translateY(20px);
  animation: entranceSlide 0.8s cubic-bezier(0.16, 1, 0.3, 1) forwards;
  animation-delay: var(--delay, 0s);
}

@keyframes entranceSlide {
  to {
    opacity: 1;
    transform: translateY(0);
  }
}

.hero-card-inner {
  display: flex;
  align-items: center;
  gap: 20px;
  position: relative;
  z-index: 1;
}

.stat-icon-wrapper {
  width: 56px;
  height: 56px;
  border-radius: 18px;
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 8px 16px -4px rgba(0, 0, 0, 0.05);
}

.stat-info {
  display: flex;
  flex-direction: column;
}

.stat-label {
  font-size: 13px;
  font-weight: 700;
  color: var(--text-muted);
  text-transform: uppercase;
  letter-spacing: 0.05em;
  /* 卡片变窄时不允许折行，否则「待处理威胁」会被拆成两行 */
  white-space: nowrap;
}

.stat-value-group {
  display: flex;
  align-items: baseline;
  gap: 8px;
  margin-top: 4px;
}

.stat-value {
  font-size: 28px;
  font-weight: 800;
  color: var(--text-primary);
  line-height: 1;
}

.stat-trend {
  font-size: 12px;
  font-weight: 700;
  display: flex;
  align-items: center;
  gap: 2px;
}
.stat-trend.up { color: #10B981; }
.stat-trend.down { color: #EF4444; }

.card-bg-glow {
  position: absolute;
  top: 0;
  left: 0;
  width: 100%;
  height: 100%;
  pointer-events: none;
}

.elite-grid {
  grid-auto-rows: minmax(180px, auto);
}

.span-4 { grid-column: span 4; }
.span-3 { grid-column: span 3; }
.span-1 { grid-column: span 1; }
.row-2 { grid-row: span 2; }
.row-1 { grid-row: span 1; }

.card-header-elite {
  display: flex;
  justify-content: space-between;
  align-items: center;
  margin-bottom: 24px;
}

.border-header {
  padding-bottom: 20px;
  border-bottom: 1px solid var(--card-border);
  margin-bottom: 0;
  padding: var(--space-lg) var(--space-xl);
}

.title-with-dot {
  display: flex;
  align-items: center;
  gap: 12px;
}

.pulse-dot {
  width: 8px;
  height: 8px;
  background: var(--primary-color);
  border-radius: 50%;
  box-shadow: 0 0 10px var(--primary-glow);
  animation: pulse 2s infinite;
}

@keyframes pulse {
  0% { transform: scale(0.95); box-shadow: 0 0 0 0 rgba(79, 70, 229, 0.4); }
  70% { transform: scale(1); box-shadow: 0 0 0 10px rgba(79, 70, 229, 0); }
  100% { transform: scale(0.95); box-shadow: 0 0 0 0 rgba(79, 70, 229, 0); }
}

.chart-viewport {
  height: 420px;
  width: 100%;
}

/* 无数据时的说明：不能只留一张空坐标系，使用者会以为是加载失败。
   不用绝对定位——父卡片的高度由图表撑开，绝对定位元素容易叠到图表上或溢出卡片 */
.chart-empty-hint {
  margin: -180px 0 24px;
  text-align: center;
  color: #94A3B8;
  font-size: 13px;
  pointer-events: none;
}

.chart-viewport-small {
  height: 280px;
  width: 100%;
}

.view-all-btn {
  font-weight: 700;
  font-size: 14px;
}

.no-padding {
  padding: 0 var(--space-xl);
}

.status-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 4px 12px;
  border-radius: 20px;
  font-size: 11px;
  font-weight: 700;
  text-transform: uppercase;
}

.status-pill.critical, .status-pill.high { background: #FEF2F2; color: #991B1B; }
.status-pill.medium { background: #FFFBEB; color: #92400E; }
.status-pill.low { background: #F1F5F9; color: #64748B; }

.status-dot.critical, .status-dot.high { background: #EF4444; }
.status-dot.medium { background: #F59E0B; }
.status-dot.low { background: #94A3B8; }

.circular-progress-group {
  display: flex;
  justify-content: center;
  align-items: center;
  padding: 24px 0;
}

.progress-label {
  display: flex;
  flex-direction: column;
  align-items: center;
}

.percentage {
  font-size: 24px;
  font-weight: 800;
  color: var(--text-primary);
}

.label {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-light);
}

/* 无合规数据时的占位。不用 0% 圆环，避免被读成"检查了但全不合格" */
.compliance-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  gap: 6px;
  width: 120px;
  min-height: 120px;
  text-align: center;
}

.compliance-empty-value {
  font-size: 24px;
  font-weight: 800;
  color: var(--text-light);
  line-height: 1;
}

.compliance-empty-label {
  font-size: 11px;
  font-weight: 600;
  color: var(--text-light);
  line-height: 1.4;
  /* 后端 gapReason 较长，限宽并允许折行，否则会撑破单列卡片 */
  max-width: 100%;
  word-break: break-word;
}

.elite-radio :deep(.el-radio-button__inner) {
  background: #F1F5F9 !important;
  border: none !important;
  color: #64748B !important;
  padding: 8px 16px !important;
  font-weight: 700 !important;
  border-radius: 10px !important;
  margin-left: 4px;
}

.elite-radio :deep(.el-radio-button__original-radio:checked + .el-radio-button__inner) {
  background: white !important;
  color: var(--primary-color) !important;
  box-shadow: 0 4px 12px rgba(0,0,0,0.08) !important;
}
</style>
