<template>
  <!--
    通知面板（非模态）。

    <h3>为什么不弹遮罩、不锁滚动、不 aria-modal</h3>
    通知不是"你必须先处理完才能继续"的东西。遮罩 + aria-modal 会把页面其余部分
    变成 inert：读屏器进不去、Tab 键出不来、背景也不许滚。对于"看一眼有哪些待办"
    这种动作，代价远大于收益 —— 用户往往只是想扫一眼，然后继续手上的事。
    所以这里是一个普通的浮层：页面照常可用，点外面不会误关，Esc 只关它自己。

    <h3>为什么用两个形态（堆叠 / 列表）</h3>
    收起时是"一叠卡"：只露最前一张，后面露出 12px 的边与递减的不透明度，
    读起来是"这里有几件事"。指针移入或键盘进入时展开成长列表（各卡自身高度、
    间隔 8），此时才逐条读。这是"一眼看数量、要看再展开"的两种需求，
    用同一个组件承载，不必做成两个面板。
  -->
  <div
    v-if="open"
    ref="panelEl"
    class="notice-panel"
    :class="{ 'is-expanded': expanded }"
    :style="panelStyle"
    role="region"
    aria-label="通知"
    @pointerenter="expand"
    @focusin="expand"
    @keydown.esc.stop="close"
  >
    <header class="notice-head">
      <div class="notice-title-row">
        <h3>通知</h3>
        <span v-if="store.unread > 0" class="notice-count">{{ store.unread > 99 ? '99+' : store.unread }}</span>
      </div>
      <div class="notice-head-actions">
        <button type="button" class="ghost-btn" :disabled="store.loading" @click="refresh">
          {{ store.loading ? '刷新中' : '刷新' }}
        </button>
        <button type="button" class="icon-btn" aria-label="关闭通知" @click="close">
          <svg viewBox="0 0 16 16" aria-hidden="true">
            <path d="M4.3 4.3a1 1 0 0 1 1.4 0L8 6.6l2.3-2.3a1 1 0 1 1 1.4 1.4L9.4 8l2.3 2.3a1 1 0 0 1-1.4 1.4L8 9.4l-2.3 2.3a1 1 0 0 1-1.4-1.4L6.6 8 4.3 5.7a1 1 0 0 1 0-1.4Z" />
          </svg>
        </button>
      </div>
    </header>

    <!-- 首次加载 -->
    <div v-if="!store.loaded && store.loading" class="notice-state">
      <div class="spinner" aria-hidden="true"></div>
      <span>正在读取待处置事项…</span>
    </div>

    <!-- 失败：如实说，不要静默显示"暂无通知" -->
    <div v-else-if="store.lastError && !store.items.length" class="notice-state is-error">
      <strong>读取失败</strong>
      <p>{{ store.lastError }}</p>
      <button type="button" class="ghost-btn" @click="refresh">重试</button>
    </div>

    <!-- 空态：说明"什么才算通知"，否则用户不知道这个面板该有什么 -->
    <div v-else-if="!aliveItems.length" class="notice-state">
      <strong>没有需要处理的事项</strong>
      <p>这里只显示未处置的严重/高危告警，以及尚未研判的检测发现。</p>
      <p class="muted">中低危告警与已处置记录在告警列表中查看。</p>
      <!-- 全部被手动移掉时，要能一键捞回来：否则用户会以为"通知被我弄没了" -->
      <button v-if="store.items.length" type="button" class="ghost-btn" @click="restoreAll">
        恢复 {{ store.items.length }} 条
      </button>
    </div>

    <!--
      卡片堆。
      堆叠态靠负 margin 重叠（不是 absolute）：这样每张卡的自然高度仍然存在，
      展开时只需把 margin 与 height 过渡回正常值，不需要额外测高再算位置。
      只有第一张的阴影是深的，其余只靠露出的边形成层次 —— 给每张都加深阴影，
      叠起来会变成一团脏糊。
    -->
    <div
      v-else
      class="notice-stack"
      :style="stackStyle"
    >
      <TransitionGroup name="notice-card">
        <article
          v-for="(item, i) in visibleItems"
          :key="item.id"
          class="notice-card"
          :class="[
            `lv-${(item.level || '').toLowerCase()}`,
            { 'is-front': i === 0, 'is-buried': !expanded && i > 0 },
          ]"
          :style="cardStyle(i)"
          :tabindex="expanded || i === 0 ? 0 : -1"
          :aria-hidden="expanded || i === 0 ? undefined : 'true'"
          role="button"
          :aria-label="`${item.title}，${levelText(item.level)}，${item.ago}。按回车查看`"
          @click="go(item)"
          @keydown.enter.prevent="go(item)"
          @keydown.space.prevent="go(item)"
        >
          <!-- 收起时藏在后面的卡不该被 Tab 到，也不该被读屏读到（展开后才算可操作） -->
          <button
            v-if="expanded || i === 0"
            type="button"
            class="card-dismiss"
            :aria-label="`移除这条通知：${item.title}`"
            @click.stop="dismiss(item)"
          >
            <svg viewBox="0 0 16 16" aria-hidden="true">
              <path d="M4.3 4.3a1 1 0 0 1 1.4 0L8 6.6l2.3-2.3a1 1 0 1 1 1.4 1.4L9.4 8l2.3 2.3a1 1 0 0 1-1.4 1.4L8 9.4l-2.3 2.3a1 1 0 0 1-1.4-1.4L6.6 8 4.3 5.7a1 1 0 0 1 0-1.4Z" />
            </svg>
          </button>

          <div class="notice-avatar">
            <span class="dot" aria-hidden="true"></span>
          </div>

          <div class="notice-main">
            <div class="notice-row-head">
              <span class="notice-row-title">{{ item.title }}</span>
              <time class="notice-time">{{ item.ago }}</time>
            </div>
            <p class="notice-summary">{{ item.summary }}</p>
            <div class="notice-meta">
              <span class="tag" :class="item.kind === 'DETECTION' ? 'tag-detect' : 'tag-alert'">
                {{ item.kind === 'DETECTION' ? '检测发现' : '告警' }}
              </span>
              <span class="lv">{{ levelText(item.level) }}</span>
              <!--
                重复次数：同一终端同类问题出现 12 次，和出现 1 次是完全不同的判断，
                只给一条标题会让人误以为刚发生。
              -->
              <span v-if="item.count > 1" class="repeat">×{{ item.count }}</span>
              <span class="agent" :title="item.agentId">{{ agentLabel(item.agentId) }}</span>
            </div>
          </div>
        </article>
      </TransitionGroup>
    </div>

    <footer v-if="aliveItems.length" class="notice-foot">
      <!-- 截断提示：积压超出面板能承载的规模时，把用户引到能做批量处置的地方 -->
      <span v-if="store.truncated" class="foot-hint">积压较多，仅显示最近的</span>
      <!-- Clear all 只在展开（列表）时出现：堆叠态下它会把整叠一次性清掉，太容易误点 -->
      <button v-if="expanded && hiddenCount > 0" type="button" class="ghost-btn muted-btn" @click="clearRest">
        清空其余 {{ hiddenCount }} 条
      </button>
      <button type="button" class="ghost-btn" @click="goAll">查看全部告警</button>
    </footer>
  </div>
</template>

<script setup lang="ts">
import { computed, nextTick, onBeforeUnmount, ref, watch } from 'vue'
import { useRouter } from 'vue-router'
import { useNoticeStore, type NoticeItem } from '@/stores/notice'

const props = defineProps<{ open: boolean }>()
const emit = defineEmits<{ (e: 'update:open', v: boolean): void }>()

const store = useNoticeStore()
const router = useRouter()
const panelEl = ref<HTMLElement | null>(null)

/**
 * 面板位置：右上角，顶栏下 12px。
 * 不跟随铃铛的实际坐标——顶栏高度与 padding 都是固定的，
 * 算一次比每次滚动重算更省，也不会在窗口缩放时抖动。
 */
const panelStyle = computed(() => ({ top: '64px', right: '24px' }))

/** 堆叠态最多显示 3 张；其余靠底部计数与「查看全部」承接 */
const VISIBLE = 3

/**
 * 本次会话内被手动移除的条目。
 *
 * <p><b>只是"我现在不想看它"，不是"这件事处理完了"。</b>
 * 所以它没有回写后端：刷新之后通知会回来，这是对的 ——
 * 一条未处置的高危告警不会因为你关掉提示就从系统里消失。
 * 如果这里真的把它们从服务端列表里去掉，用户会以为"点一下叉就处理好了"，
 * 而告警本身还在待处理队列里。
 */
const dismissed = ref<Set<string>>(new Set())

const aliveItems = computed(() => store.items.filter((it) => !dismissed.value.has(it.id)))

const visibleItems = computed(() =>
  aliveItems.value.slice(0, expanded.value ? aliveItems.value.length : VISIBLE)
)
const hiddenCount = computed(() => Math.max(0, aliveItems.value.length - VISIBLE))

/**
 * 收起 = 堆叠，展开 = 列表。
 * <p>默认收起：打开面板的第一眼应该是"有几件事"，而不是一屏文字。
 * 指针移入或键盘进入即展开 —— 鼠标用户点完铃铛手就在附近，
 * 键盘用户的焦点本来也会进到面板里，两种入口都不会被卡在堆叠态。
 */
const expanded = ref(false)

function expand() {
  expanded.value = true
}

/**
 * 第一张卡的自然高度，堆叠时用它来统一后面卡片的可见高度。
 * <p>不测这个值，后面每张卡按自己内容的高度往上叠，
 * 露出来的边宽窄不一，看起来像排版错乱而不是"一叠"。
 */
const frontH = ref(0)
let ro: ResizeObserver | null = null

function measureFront() {
  const el = panelEl.value?.querySelector('.notice-card.is-front') as HTMLElement | null
  if (el && el.offsetHeight) frontH.value = el.offsetHeight
}

watch(
  () => store.items.length,
  async () => {
    await nextTick()
    measureFront()
  }
)

/** 把第一张卡的高度作为 CSS 变量传给后面那些卡（堆叠时它们要钉到这个高度） */
const stackStyle = computed(() => {
  if (expanded.value || !frontH.value) return {}
  return { '--front-h': `${frontH.value}px` } as Record<string, string>
})

/**
 * 每张卡的位置。
 * <p>堆叠态：第 i 张整体下移 i*12，高度钉在第一张的高度，于是只有底部 12px 露出来。
 * 展开态：全部归位，间隔 8，高度回到自身自然高度。
 */
function cardStyle(i: number) {
  if (expanded.value) {
    return { zIndex: String(visibleItems.value.length - i), height: '' }
  }
  if (i === 0) return { zIndex: String(VISIBLE + 1), height: '' }
  return {
    zIndex: String(VISIBLE + 1 - i),
    height: `${frontH.value}px`,
    opacity: i === 1 ? '0.95' : '0.9',
  }
}

function levelText(l: string) {
  const m: Record<string, string> = {
    CRITICAL: '严重', HIGH: '高危', MEDIUM: '中危', LOW: '低危',
  }
  return m[String(l || '').toUpperCase()] || l || ''
}

/**
 * 终端标识：优先给主机名。
 * 通知接口只带 agentId（`AGENT-5A18...`），对人没有意义；
 * 目录里查不到时退化成后 8 位，至少比 32 位机器码好认。
 */
const hostMap = ref<Record<string, string>>({})

async function loadHostNames() {
  try {
    // 动态 import：这个映射只影响显示，取不到也不能让通知面板打不开
    const { getAssets } = await import('@/api/asset')
    const res: any = await getAssets({ page: 1, size: 500 })
    const rows = res?.data?.records || res?.data || []
    const m: Record<string, string> = {}
    for (const r of rows) {
      if (r?.agentId && r?.hostname) m[r.agentId] = r.hostname
    }
    hostMap.value = m
  } catch {
    /* 拿不到就退化成短 ID */
  }
}

function agentLabel(agentId: string) {
  if (!agentId) return ''
  return hostMap.value[agentId] || agentId.slice(-8)
}

function close() {
  emit('update:open', false)
}

async function refresh() {
  await store.refresh()
  await nextTick()
  measureFront()
}

/**
 * 移除一条。
 *
 * <p>只从这次视图里移掉，不删除告警本身 —— 见 dismissed 的说明。
 */
function dismiss(item: NoticeItem) {
  dismissed.value = new Set(dismissed.value).add(item.id)
}

function clearRest() {
  const next = new Set(dismissed.value)
  for (const it of visibleItems.value) next.add(it.id)
  dismissed.value = next
}

/** 把本轮手动移掉的全部捞回来。清除只是"暂时不想看"，必须能撤销 */
function restoreAll() {
  dismissed.value = new Set()
}

function go(item: NoticeItem) {
  if (!item.route) return
  close()
  router.push(item.route)
}

function goAll() {
  close()
  router.push('/alerts')
}

watch(
  () => props.open,
  async (v) => {
    if (!v) {
      // 关掉就把展开态复位：下次打开又该先看到"有几件事"
      expanded.value = false
      return
    }
    await nextTick()
    measureFront()
    // 位置已经可见了才去改数据：先请求再显示，面板会空白几百毫秒，
    // 用户会以为点了没反应
    await store.refresh()
    // 通知接口只带 agentId，主机名要单独查一次目录。
    // 不能 await 在 refresh 之前：那会让面板多等一个请求才出内容，
    // 而主机名只影响"那一小行字"，晚 200ms 补上完全可以接受。
    loadHostNames()
    await nextTick()
    measureFront()
  }
)

// 尺寸变化（窗口缩放、条目增减）后重新测第一张的高度
watch(
  panelEl,
  (el) => {
    ro?.disconnect()
    if (!el || typeof ResizeObserver === 'undefined') return
    ro = new ResizeObserver(() => measureFront())
    ro.observe(el)
  },
  { flush: 'post' }
)

onBeforeUnmount(() => {
  ro?.disconnect()
  ro = null
})
</script>

<style scoped>
/*
  面板本体。
  无遮罩：页面其余部分照常可交互（这是通知，不是对话框）。

  外框 372 = 卡片 344 + 左右 12 内边距 + 1px 边框×2。
  规范里的 344 说的是**卡片**的宽度，不是容器：把容器设成 344，
  减掉内边距与边框后卡片只剩 318，肉眼看上去比规格窄了一圈，
  而且与铃铛右缘的对齐也会差 26px。
*/
.notice-panel {
  position: fixed;
  box-sizing: border-box;
  /*
    外框 370 = 卡片 344 + 左右 12 内边距 + 1px 边框×2。

    规范里的 344 说的是**卡片**的宽度，不是容器。这条容易算错：
    把容器设成 344（border-box）之后，减掉内边距和边框，卡片只剩 318，
    看上去比规格窄一圈；设成 372 又多了 2（372-24-2=346）。
    实测 370 才正好得到 344。
  */
  width: 370px;
  max-height: min(70vh, 560px);
  display: flex;
  flex-direction: column;
  padding: 12px;
  border-radius: 24px;
  background: linear-gradient(180deg, #ffffff 0%, #f8fafc 100%);
  border: 1px solid rgba(214, 219, 227, 0.95);
  box-shadow:
    0 28px 60px rgba(17, 24, 39, 0.14),
    0 6px 16px rgba(17, 24, 39, 0.06);
  z-index: 3900;
  /* 展开时允许列表滚动；堆叠态不会超出 */
  overflow-y: auto;
  overscroll-behavior: contain;
}

.notice-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 4px 10px;
  flex: 0 0 auto;
}

.notice-title-row {
  display: flex;
  align-items: center;
  gap: 8px;
}

.notice-title-row h3 {
  margin: 0;
  font-size: 14px;
  line-height: 20px;
  font-weight: 600;
  color: var(--text-primary, #0f172a);
}

.notice-count {
  min-width: 20px;
  height: 20px;
  padding: 0 6px;
  border-radius: 10px;
  background: var(--tone-red, #dc2626);
  color: #fff;
  font-size: 11.5px;
  font-weight: 700;
  line-height: 20px;
  text-align: center;
}

.notice-head-actions {
  display: flex;
  align-items: center;
  gap: 6px;
}

.ghost-btn {
  height: 28px;
  padding: 0 10px;
  border-radius: 12px;
  border: 1px solid rgba(214, 219, 227, 0.95);
  background: #fff;
  color: var(--text-secondary, #334155);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.ghost-btn:hover:not(:disabled) {
  background: var(--tone-indigo-soft, #eef2ff);
  border-color: var(--tone-indigo-line, #c7d2fe);
  color: var(--tone-indigo, #4f46e5);
}

.ghost-btn:disabled {
  opacity: 0.55;
  cursor: default;
}

.muted-btn {
  color: var(--text-muted, #64748b);
}

/* 关闭：与卡片内控件同尺度（28 / 10 圆角） */
.icon-btn {
  width: 28px;
  height: 28px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  border: 0;
  border-radius: 10px;
  background: transparent;
  color: var(--text-light, #94a3b8);
  cursor: pointer;
}

.icon-btn svg {
  width: 12px;
  height: 12px;
  fill: currentColor;
}

.icon-btn:hover {
  background: rgba(15, 23, 42, 0.05);
  color: var(--text-secondary, #334155);
}

.ghost-btn:focus-visible,
.icon-btn:focus-visible,
.card-dismiss:focus-visible {
  outline: 2px solid var(--tone-indigo, #4f46e5);
  outline-offset: 1px;
}

/* ===== 卡片堆 ===== */

.notice-stack {
  display: flex;
  flex-direction: column;
  flex: 0 0 auto;
}

.notice-card {
  position: relative;
  display: flex;
  gap: 12px;
  padding: 12px;
  border-radius: 24px;
  border: 1px solid rgba(214, 219, 227, 0.9);
  background: #fff;
  cursor: pointer;
  box-sizing: border-box;
  /* 堆叠/展开切换：移动与尺寸同时过渡，肉眼看是"这叠卡散开" */
  transition:
    margin-top 380ms cubic-bezier(0.32, 0.72, 0, 1),
    height 380ms cubic-bezier(0.32, 0.72, 0, 1),
    opacity 380ms cubic-bezier(0.32, 0.72, 0, 1),
    box-shadow 240ms ease,
    border-color 240ms ease;
  overflow: hidden;
  /*
    负 margin 造成重叠：后面每张卡上移到"第一张的底边再减去 12"，
    于是它露出的正好是底部 12px。第一张不加，它是完整的。
    用 margin 而不是 absolute，是因为卡的自然高度要留着 ——
    展开时只需把 margin 换回 8，不用重算位置。
  */
  margin-top: 8px;
}

.notice-card:first-child {
  margin-top: 0;
}

/* 堆叠态：后面的卡被压到第一张下面，只露边 */
.notice-card.is-buried {
  margin-top: calc(12px - var(--front-h, 80px));
  box-shadow: none;
}

/*
  藏在下面的卡，正文要整块隐掉。
  <p>只靠"裁到 12px"是不够的：露出来的那 12px 正好落在卡的底部，
  而底部是标签行，于是会在第一张卡下沿透出半行「高危 ×279 AGENT-xxx」，
  看上去像排版错位而不是"一叠"。藏掉内容后露出的才是干净的卡边。
  <p>用 opacity 而不是 visibility：展开时能和位移一起淡回来，
  不会出现"内容先跳出来、卡片后散开"的错拍。
*/
.notice-card.is-buried .notice-avatar,
.notice-card.is-buried .notice-main {
  opacity: 0;
  transition: opacity 160ms ease;
}

.notice-avatar,
.notice-main {
  transition: opacity 260ms ease;
}

/* 只有最前那张有深阴影。每张都加会叠成一团脏糊 */
.notice-card.is-front {
  box-shadow: 0 12px 26px rgba(17, 24, 39, 0.1);
}

.notice-card:hover {
  border-color: rgba(199, 210, 254, 0.95);
}

.notice-card:focus-visible {
  outline: 2px solid var(--tone-indigo, #4f46e5);
  outline-offset: 2px;
}

/*
  单卡关闭：平时不显示，指针在卡上（或键盘聚焦）才浮现。
  常驻一个叉会让每张卡看起来都在催促"关掉我"。
*/
.card-dismiss {
  position: absolute;
  top: 8px;
  left: 8px;
  width: 24px;
  height: 24px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
  padding: 0;
  border: 1px solid rgba(214, 219, 227, 0.95);
  border-radius: 10px;
  background: rgba(255, 255, 255, 0.96);
  color: var(--text-light, #94a3b8);
  cursor: pointer;
  opacity: 0;
  transform: scale(0.9);
  transition: opacity 160ms ease, transform 160ms ease;
  z-index: 2;
}

.card-dismiss svg {
  width: 10px;
  height: 10px;
  fill: currentColor;
}

.notice-card:hover .card-dismiss,
.card-dismiss:focus-visible {
  opacity: 1;
  transform: scale(1);
}

.card-dismiss:hover {
  color: var(--text-secondary, #334155);
  background: #fff;
}

/* 头像与右侧按钮同心：32 见方 */
.notice-avatar {
  flex: 0 0 auto;
  width: 32px;
  height: 32px;
  border-radius: 12px;
  display: flex;
  align-items: center;
  justify-content: center;
  background: var(--tone-slate-soft, #f8fafc);
  border: 1px solid rgba(226, 232, 240, 0.9);
}

.notice-avatar .dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: var(--tone-slate, #64748b);
}

.lv-critical .notice-avatar { background: var(--tone-red-soft, #fef2f2); border-color: var(--tone-red-line, #fecaca); }
.lv-critical .notice-avatar .dot { background: var(--tone-red, #dc2626); }
.lv-high .notice-avatar { background: var(--tone-amber-soft, #fffbeb); border-color: var(--tone-amber-line, #fde68a); }
.lv-high .notice-avatar .dot { background: var(--tone-amber, #d97706); }
.lv-medium .notice-avatar { background: var(--tone-indigo-soft, #eef2ff); border-color: var(--tone-indigo-line, #c7d2fe); }
.lv-medium .notice-avatar .dot { background: var(--tone-indigo, #4f46e5); }

.notice-main {
  flex: 1 1 auto;
  min-width: 0;
}

.notice-row-head {
  display: flex;
  align-items: baseline;
  gap: 8px;
  justify-content: space-between;
}

.notice-row-title {
  font-size: 14px;
  line-height: 20px;
  font-weight: 600;
  color: var(--text-primary, #0f172a);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.notice-time {
  flex: 0 0 auto;
  font-size: 11.5px;
  line-height: 20px;
  color: var(--text-light, #94a3b8);
}

/* 正文最多 3 行 */
.notice-summary {
  margin: 2px 0 0;
  font-size: 13px;
  line-height: 20px;
  color: var(--text-muted, #64748b);
  display: -webkit-box;
  -webkit-line-clamp: 3;
  -webkit-box-orient: vertical;
  overflow: hidden;
}

.notice-meta {
  display: flex;
  align-items: center;
  gap: 6px;
  margin-top: 6px;
  flex-wrap: wrap;
}

.tag {
  height: 18px;
  padding: 0 6px;
  border-radius: 6px;
  font-size: 11px;
  line-height: 18px;
  font-weight: 600;
}

.tag-alert { background: var(--tone-red-soft, #fef2f2); color: var(--tone-red, #dc2626); }
.tag-detect { background: var(--tone-indigo-soft, #eef2ff); color: var(--tone-indigo, #4f46e5); }

.lv {
  font-size: 11px;
  font-weight: 700;
  color: var(--text-secondary, #334155);
}

/* 重复次数用中性灰底：它是"频次"信息，不是风险等级，不该抢红色的注意力 */
.repeat {
  height: 18px;
  padding: 0 6px;
  border-radius: 6px;
  background: rgba(15, 23, 42, 0.06);
  color: var(--text-secondary, #334155);
  font-size: 11px;
  line-height: 18px;
  font-weight: 700;
}

.agent {
  font-size: 11px;
  color: var(--text-light, #94a3b8);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 140px;
}

.notice-state {
  padding: 24px 12px;
  text-align: center;
  color: var(--text-muted, #64748b);
  font-size: 12.5px;
  line-height: 20px;
}

.notice-state strong {
  display: block;
  margin-bottom: 6px;
  font-size: 13px;
  color: var(--text-secondary, #334155);
}

.notice-state p {
  margin: 0;
}

.notice-state .muted {
  color: var(--text-light, #94a3b8);
}

.notice-state.is-error strong {
  color: var(--tone-red, #dc2626);
}

.spinner {
  width: 18px;
  height: 18px;
  margin: 0 auto 8px;
  border: 2px solid rgba(79, 70, 229, 0.18);
  border-top-color: var(--tone-indigo, #4f46e5);
  border-radius: 50%;
  animation: spin 700ms linear infinite;
}

@keyframes spin {
  to { transform: rotate(360deg); }
}

.notice-foot {
  padding-top: 8px;
  display: flex;
  align-items: center;
  justify-content: flex-end;
  gap: 8px;
  flex: 0 0 auto;
}

.foot-hint {
  margin-right: auto;
  font-size: 11.5px;
  color: var(--tone-amber, #d97706);
}

/* 新卡到达：从上方 56px 滑下落到堆上，同时从轻模糊清出 */
.notice-card-enter-active {
  transition:
    transform 560ms cubic-bezier(0.32, 0.72, 0, 1),
    opacity 560ms cubic-bezier(0.32, 0.72, 0, 1),
    filter 560ms cubic-bezier(0.32, 0.72, 0, 1);
}

.notice-card-enter-from {
  transform: translateY(-56px);
  opacity: 0;
  filter: blur(6px);
}

/* 移除：向右滑 48px 并淡出，下方卡片 400ms 补位 */
.notice-card-leave-active {
  transition:
    transform 260ms ease-in,
    opacity 260ms ease-in;
}

.notice-card-leave-to {
  transform: translateX(48px);
  opacity: 0;
}

.notice-card-move {
  transition: transform 400ms cubic-bezier(0.32, 0.72, 0, 1);
}

/* 减少动效：保留状态变化与约 150ms 淡出，去掉位移、缩放、模糊 */
@media (prefers-reduced-motion: reduce) {
  .notice-card {
    transition: opacity 150ms linear;
  }
  .notice-card-enter-active,
  .notice-card-leave-active,
  .notice-card-move {
    transition: opacity 150ms linear;
  }
  .notice-card-enter-from {
    transform: none;
    filter: none;
  }
  .notice-card-leave-to {
    transform: none;
  }
  .card-dismiss {
    transition: opacity 150ms linear;
    transform: none;
  }
  .spinner {
    animation-duration: 2s;
  }
}

/*
  触屏：没有 hover，所以不靠"移入展开"，改成点按铃铛后直接展开。
  这里用 hover:none 把堆叠态也放开 —— 手指点不到藏在下面的卡，
  留一个只有 12px 的边可点，等于让它们不可用。
*/
@media (hover: none) {
  .notice-card.is-buried {
    margin-top: 8px;
    opacity: 1 !important;
    height: auto !important;
  }
  .card-dismiss {
    opacity: 1;
    transform: none;
  }
}

@media (max-width: 480px) {
  .notice-panel {
    width: calc(100vw - 24px);
    right: 12px !important;
  }
}

@media (prefers-color-scheme: dark) {
  .notice-panel {
    background: linear-gradient(180deg, #1b2130 0%, #151a26 100%);
    border-color: rgba(255, 255, 255, 0.09);
    box-shadow: 0 28px 60px rgba(0, 0, 0, 0.5);
  }
  .notice-card {
    background: #1e2533;
    border-color: rgba(255, 255, 255, 0.08);
  }
  .notice-row-title { color: #f1f5f9; }
  .notice-summary { color: #94a3b8; }
  .notice-title-row h3 { color: #f1f5f9; }
  .ghost-btn {
    background: rgba(255, 255, 255, 0.06);
    border-color: rgba(255, 255, 255, 0.12);
    color: #cbd5e1;
  }
  .card-dismiss {
    background: rgba(30, 37, 51, 0.96);
    border-color: rgba(255, 255, 255, 0.12);
  }
  .icon-btn:hover { background: rgba(255, 255, 255, 0.08); }
}
</style>
