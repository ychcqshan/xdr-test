<template>
  <!--
    顶部居中的 toast 栈。

    用 popover="manual" + showPopover() 进入浏览器 top layer：
    这样不必和页面里那些 z-index 上千的弹窗（el-dialog 是 2000+、
    el-select 的下拉是 3000+）抢层级，也不受任何父容器的 transform 影响。
    不支持 Popover API 的环境退回 position: fixed（见样式里的 @supports）。

    aria-live 区域是**常驻**的：这个容器一直挂在 DOM 里，只改里面的文字。
    如果每次 toast 都新建一个带文字的 live region，读屏器往往不播报——
    节点插入的同时就带上了文本，辅助技术认为"这不是后来发生的变化"。
  -->
  <div
    ref="hostEl"
    class="toast-host"
    popover="manual"
    role="status"
    aria-live="polite"
    aria-atomic="false"
    @keydown.esc="closeFocused"
  >
    <TransitionGroup name="toast" tag="div" class="toast-stack">
      <div
        v-for="item in toasts"
        :key="item.id"
        :ref="(el) => setCardRef(item.id, el)"
        class="toast-card"
        :class="`is-${item.type}`"
        @mouseenter="hold(item.id)"
        @mouseleave="release(item.id)"
        @focusin="hold(item.id)"
        @focusout="release(item.id)"
      >
        <!--
          原地换内容（progress → result、等待撤销 → 已撤销）：
          旧内容先模糊上移 5px 出去（180ms），新内容再从下方 5px 模糊进来，
          图标另外从 -40° 半尺寸转入。用 swapSeq 当 key，
          连续换两次也能各自播一次，布尔标志做不到这点。
        -->
        <Transition name="swap" mode="out-in">
          <div :key="item.swapSeq" class="toast-content">
            <div class="toast-icon" :class="`ico-${item.type}`">
              <!-- 进行中：环。它自己转，不与其他图标共用动画 -->
              <svg v-if="item.type === 'progress'" viewBox="0 0 24 24" aria-hidden="true" class="spin">
                <circle cx="12" cy="12" r="8" fill="none" stroke="currentColor" stroke-opacity="0.28" stroke-width="2.6" />
                <path d="M12 4a8 8 0 0 1 8 8" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" />
              </svg>
              <svg v-else-if="item.type === 'success'" viewBox="0 0 24 24" aria-hidden="true">
                <path d="M20 6.5a1.4 1.4 0 0 1 0 2L10.9 17.6a1.4 1.4 0 0 1-2 0l-4.9-4.9a1.4 1.4 0 1 1 2-2l3.9 3.9 8.1-8.1a1.4 1.4 0 0 1 2 0Z" />
              </svg>
              <svg v-else-if="item.type === 'error'" viewBox="0 0 24 24" aria-hidden="true">
                <path d="M12 2.4a9.6 9.6 0 1 0 0 19.2 9.6 9.6 0 0 0 0-19.2Zm0 4.6a1.3 1.3 0 0 1 1.3 1.3v4.6a1.3 1.3 0 0 1-2.6 0V8.3A1.3 1.3 0 0 1 12 7Zm0 11.6a1.5 1.5 0 1 1 0-3 1.5 1.5 0 0 1 0 3Z" />
              </svg>
              <svg v-else-if="item.type === 'warning'" viewBox="0 0 24 24" aria-hidden="true">
                <path d="M10.7 3.4a1.5 1.5 0 0 1 2.6 0l8.3 15a1.5 1.5 0 0 1-1.3 2.2H3.7a1.5 1.5 0 0 1-1.3-2.2l8.3-15ZM12 7.8a1.3 1.3 0 0 0-1.3 1.3v3.7a1.3 1.3 0 0 0 2.6 0V9.1A1.3 1.3 0 0 0 12 7.8Zm0 8.6a1.5 1.5 0 1 0 0-3 1.5 1.5 0 0 0 0 3Z" />
              </svg>
              <svg v-else viewBox="0 0 24 24" aria-hidden="true">
                <path d="M12 2.4a9.6 9.6 0 1 0 0 19.2 9.6 9.6 0 0 0 0-19.2Zm0 4a1.3 1.3 0 0 1 1.3 1.3v.3a1.3 1.3 0 0 1-2.6 0v-.3A1.3 1.3 0 0 1 12 6.4Zm0 4.8a1.3 1.3 0 0 1 1.3 1.3v4.6a1.3 1.3 0 0 1-2.6 0v-4.6a1.3 1.3 0 0 1 1.3-1.3Z" />
              </svg>
            </div>

            <div class="toast-body">
              <div class="toast-msg">{{ item.message }}</div>
              <div v-if="item.detail" class="toast-detail">{{ item.detail }}</div>
            </div>
          </div>
        </Transition>

        <!--
          带倒计时的动作按钮（撤销）。
          按钮里同时给"还剩几秒"和"点什么"：只有环没有字，用户不知道自己能点它做什么；
          只有字没有环，用户不知道窗口什么时候关上。
        -->
        <button
          v-if="item.action"
          type="button"
          class="toast-action"
          :class="{ 'has-countdown': item.action.countdown }"
          :aria-label="actionAriaLabel(item)"
          @click="runAction(item)"
        >
          <span v-if="item.action.countdown" class="ring" aria-hidden="true">
            <svg viewBox="0 0 20 20">
              <circle cx="10" cy="10" r="8" fill="none" stroke="currentColor" stroke-opacity="0.22" stroke-width="2" />
              <circle
                class="ring-bar"
                cx="10"
                cy="10"
                r="8"
                fill="none"
                stroke="currentColor"
                stroke-width="2"
                stroke-linecap="round"
                :style="ringStyle(item)"
              />
            </svg>
            <em class="ring-num">{{ secondsLeft(item) }}</em>
          </span>
          <span class="toast-action-label">{{ item.action.label }}</span>
        </button>

        <button
          type="button"
          class="toast-close"
          aria-label="关闭提示"
          @click="remove(item.id)"
        >
          <svg viewBox="0 0 16 16" aria-hidden="true">
            <path d="M4.3 4.3a1 1 0 0 1 1.4 0L8 6.6l2.3-2.3a1 1 0 1 1 1.4 1.4L9.4 8l2.3 2.3a1 1 0 0 1-1.4 1.4L8 9.4l-2.3 2.3a1 1 0 0 1-1.4-1.4L6.6 8 4.3 5.7a1 1 0 0 1 0-1.4Z" />
          </svg>
        </button>

        <!--
          扫光只在"这件事已经完成"时跑一次：入场、progress 转结果、撤销之后。
          还在等用户选择的 toast 不扫——扫光会读成"已经结束了，不用管了"。
          sheenSeq 当 key：同一张卡第二次完成时也能重播。
        -->
        <span
          v-if="item.sheen"
          :key="`sheen-${item.sheenSeq}`"
          class="toast-sheen"
          aria-hidden="true"
        ></span>
      </div>
    </TransitionGroup>
  </div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref, computed, watch } from 'vue'
import { toasts, mounted, remove, pause, resume, type ToastItem } from './toastStore'

const hostEl = ref<HTMLElement | null>(null)

/** id → 卡片元素，Escape 时用来判断"焦点在哪张卡上" */
const cardEls = new Map<number, HTMLElement>()
function setCardRef(id: number, el: any) {
  if (el instanceof HTMLElement) cardEls.set(id, el)
  else cardEls.delete(id)
}

/**
 * 悬停/聚焦都暂停计时。
 * <p>只做鼠标离开不够：键盘用户 Tab 到「撤销」按钮上时，
 * 卡片如果照常倒计时消失，按钮会在手底下消失。
 */
function hold(id: number) {
  pause(id)
}
function release(id: number) {
  resume(id)
}

/**
 * Escape 关闭"当前焦点所在的那一张"。
 * <p>不关别的：toast 在 top layer 上，模态框打开时按 Esc 应该先关模态框，
 * 这里若无差别地关掉最近一条 toast，会和弹窗的 Esc 打架。
 */
function closeFocused() {
  const active = document.activeElement
  if (!active) return
  for (const [id, el] of cardEls) {
    if (el.contains(active)) {
      remove(id)
      return
    }
  }
}

function runAction(item: ToastItem) {
  try {
    item.action?.run()
  } finally {
    // run 里若已经用同 key 覆写成"已撤销"，这张卡就还在，别重复删
    if (item.action && toasts.value.some((t) => t.id === item.id)) remove(item.id)
  }
}

/**
 * 秒数需要一个会走的钟。
 * <p>只在真的有带倒计时的按钮时才起定时器：常态下没有这种 toast 时，
 * 页面里不该有一个常驻的 250ms interval。
 */
const now = ref(Date.now())
let ticker: number | null = null

const hasCountdown = computed(() =>
  toasts.value.some((t) => t.action?.countdown && t.duration > 0 && !t.paused)
)

function stopTicker() {
  if (ticker !== null) {
    window.clearInterval(ticker)
    ticker = null
  }
}

watch(
  hasCountdown,
  (on) => {
    if (on && ticker === null) {
      ticker = window.setInterval(() => {
        now.value = Date.now()
        if (!hasCountdown.value) stopTicker()
      }, 250)
    } else if (!on) {
      stopTicker()
    }
  },
  { immediate: true }
)

/** 剩余毫秒：暂停时用冻结的 remain，不停时用 startedAt 推算 */
function remainingMs(item: ToastItem): number {
  if (item.paused) return item.remain
  return Math.max(0, item.remain - (now.value - item.startedAt))
}

function secondsLeft(item: ToastItem): number {
  return Math.max(0, Math.ceil(remainingMs(item) / 1000))
}

/** 环按剩余比例排空：周长 2πr，r=8 → 50.27 */
const RING_C = 2 * Math.PI * 8

function ringStyle(item: ToastItem) {
  const total = item.duration || 1
  const ratio = Math.min(1, Math.max(0, remainingMs(item) / total))
  return {
    strokeDasharray: `${RING_C}`,
    strokeDashoffset: `${RING_C * (1 - ratio)}`,
    // 暂停时环要停住，不能继续走
    transition: item.paused ? 'none' : 'stroke-dashoffset 250ms linear',
  }
}

function actionAriaLabel(item: ToastItem): string {
  if (!item.action) return ''
  if (!item.action.countdown) return item.action.label
  const s = secondsLeft(item)
  return s > 0 ? `${item.action.label}，还剩 ${s} 秒` : item.action.label
}

onMounted(() => {
  // 进入 top layer：避免与页面内 z-index 体系互相压制
  const el = hostEl.value
  if (el && typeof el.showPopover === 'function') {
    try {
      el.showPopover()
    } catch {
      /* 已在 top layer 或浏览器不支持，样式里的 fixed 兜底会接管 */
    }
  }
  mounted.value = true
})

onBeforeUnmount(() => {
  mounted.value = false
  stopTicker()
  cardEls.clear()
})
</script>

<style scoped>
/* 顶部居中、距顶 12px */
.toast-host {
  position: fixed;
  /*
    必须先清 popover 的默认 inset:0，再设 top/left —— 顺序反了会静默丢掉定位。
    inset 是 top/right/bottom/left 的**简写**，写在后面会把上面设好的
    top:12px / left:50% 一起重置成 auto：于是 top 回到静态位置 0、
    left:auto 变成 0，只剩 transform:translateX(-50%) 把卡片推到视口外
    （实测 left:-140px）。这类错误在浏览器里只表现为"toast 不出现"，
    不报任何错，所以顺序必须固定为 先 inset:auto 后 top/left。
  */
  inset: auto;
  top: 12px;
  left: 50%;
  transform: translateX(-50%);
  z-index: 4000;
  display: flex;
  flex-direction: column;
  align-items: center;
  pointer-events: none;
  padding: 0;
  margin: 0;
  border: 0;
  background: transparent;
  overflow: visible;
}

/* 不支持 Popover API 时仍要靠 fixed 定位（上面的 inset:auto 已保证不被拉伸） */
@supports not (position: fixed) {
  .toast-host {
    position: absolute;
  }
}

.toast-stack {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 8px;
}

.toast-card {
  position: relative;
  display: flex;
  align-items: center;
  gap: 8px;
  min-width: 280px;
  max-width: min(520px, calc(100vw - 32px));
  min-height: 40px;
  box-sizing: border-box;
  /*
    竖向 5px 而不是 10px：卡片高度由最高的那个内部形状决定，而关闭按钮是 28。
    28 + 5*2 + 1*2（边框）= 40，正好是规格里的高度。
    写 10px 的话卡片会被撑到 50 —— 只是"看起来厚一点"，
    但和规格对不上，也让一行提示占据了两行文字的视觉重量。
  */
  padding: 5px 12px;
  border-radius: 16px;
  /* 白面到极浅冷灰的竖向渐变，配合 1px 冷边与双层阴影形成"浮起"的错觉 */
  background: linear-gradient(180deg, #ffffff 0%, #f7f9fc 100%);
  border: 1px solid rgba(214, 219, 227, 0.95);
  box-shadow:
    0 16px 36px rgba(17, 24, 39, 0.08),
    0 3px 10px rgba(17, 24, 39, 0.05);
  pointer-events: auto;
  overflow: hidden;
  will-change: transform, opacity, filter;
}

/* 图标 + 文字作为一个整体：换内容时一起动，不逐个元素错峰 */
.toast-content {
  flex: 1 1 auto;
  min-width: 0;
  display: flex;
  align-items: center;
  gap: 8px;
}

/* 内部同心形状：外 16 圆角，图标底座 8 圆角、24 见方 */
.toast-icon {
  flex: 0 0 auto;
  width: 24px;
  height: 24px;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: transform 320ms cubic-bezier(0.25, 0.1, 0.25, 1), opacity 320ms linear;
}

.toast-icon svg {
  width: 15px;
  height: 15px;
  fill: currentColor;
}

/*
  完成图标的软底：accent 色浅底 + accent 色勾。
  比实心色块安静 —— 实心大红块会让人以为出了事，而这里只是"做完了"。
*/
.ico-success { background: var(--tone-green-soft, #e7f6ef); color: var(--tone-green, #059669); }
.ico-error   { background: var(--tone-red-soft, #fdeaea); color: var(--tone-red, #dc2626); }
.ico-warning { background: var(--tone-amber-soft, #fdf3e2); color: var(--tone-amber, #d97706); }
.ico-info,
.ico-progress { background: var(--tone-indigo-soft, #eef2ff); color: var(--tone-indigo, #4f46e5); }

.ico-progress .spin {
  animation: toast-spin 900ms linear infinite;
}

@keyframes toast-spin {
  to { transform: rotate(360deg); }
}

.toast-body {
  flex: 1 1 auto;
  min-width: 0;
}

.toast-msg {
  font-size: 14px;
  line-height: 20px;
  font-weight: 600;
  color: var(--text-primary, #0f172a);
  word-break: break-word;
}

.toast-detail {
  margin-top: 2px;
  font-size: 12.5px;
  line-height: 18px;
  color: var(--text-muted, #64748b);
  word-break: break-word;
}

/*
  动作与关闭：28 见方、10 圆角 —— 与 16 外圆角递减对齐。
  按钮平时只是 accent 文字，hover 才着色：常态着色会抢过正文。
*/
.toast-action {
  flex: 0 0 auto;
  display: inline-flex;
  align-items: center;
  gap: 6px;
  height: 28px;
  padding: 0 8px;
  border-radius: 10px;
  border: 1px solid transparent;
  background: transparent;
  color: var(--tone-indigo, #4f46e5);
  font-size: 13px;
  font-weight: 600;
  cursor: pointer;
}

.toast-action:hover {
  background: var(--tone-indigo-soft, #eef2ff);
  border-color: rgba(214, 219, 227, 0.95);
}

.toast-action:focus-visible {
  outline: 2px solid var(--tone-indigo, #4f46e5);
  outline-offset: 1px;
}

/* 倒计时环：按钮里的小圆环 + 中心秒数 */
.toast-action .ring {
  position: relative;
  flex: 0 0 auto;
  width: 18px;
  height: 18px;
  display: inline-flex;
  align-items: center;
  justify-content: center;
}

.toast-action .ring svg {
  position: absolute;
  inset: 0;
  width: 18px;
  height: 18px;
  fill: none;
  transform: rotate(-90deg);
  transform-origin: 9px 9px;
}

.toast-action .ring-num {
  position: relative;
  font-size: 9.5px;
  line-height: 1;
  font-style: normal;
  font-weight: 700;
  font-variant-numeric: tabular-nums;
  color: var(--tone-indigo, #4f46e5);
}

.toast-close {
  flex: 0 0 auto;
  width: 28px;
  height: 28px;
  padding: 0;
  border: 0;
  border-radius: 10px;
  background: transparent;
  color: var(--text-light, #94a3b8);
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
}

.toast-close svg {
  width: 12px;
  height: 12px;
  fill: currentColor;
}

.toast-close:hover {
  color: var(--text-secondary, #334155);
  background: rgba(15, 23, 42, 0.05);
}

.toast-close:focus-visible {
  outline: 2px solid var(--tone-indigo, #4f46e5);
  outline-offset: 1px;
}

/* 完成时的一次性扫光：从左到右掠过，只在入场结束后跑一遍 */
.toast-sheen {
  position: absolute;
  top: 0;
  bottom: 0;
  width: 40%;
  left: -40%;
  background: linear-gradient(
    100deg,
    rgba(255, 255, 255, 0) 0%,
    rgba(255, 255, 255, 0.75) 50%,
    rgba(255, 255, 255, 0) 100%
  );
  pointer-events: none;
  opacity: 0;
  animation: toast-sheen 900ms ease-out 500ms 1;
}

@keyframes toast-sheen {
  0%   { left: -40%; opacity: 0; }
  20%  { opacity: 1; }
  100% { left: 100%; opacity: 0; }
}

/* 入场：500ms，从上方 10px 落下 + 96% 缩放 + 8px 模糊 */
.toast-enter-active {
  transition:
    transform 500ms cubic-bezier(0.25, 0.1, 0.25, 1),
    opacity 500ms cubic-bezier(0.25, 0.1, 0.25, 1),
    filter 500ms cubic-bezier(0.25, 0.1, 0.25, 1);
}

.toast-leave-active {
  transition:
    transform 220ms ease-in,
    opacity 220ms ease-in,
    filter 220ms ease-in;
  position: absolute;
}

.toast-enter-from {
  transform: translateY(-10px) scale(0.96);
  opacity: 0;
  filter: blur(8px);
}

.toast-leave-to {
  transform: translateY(-6px) scale(0.98);
  opacity: 0;
  filter: blur(6px);
}

/*
  原地换内容：旧行 180ms 模糊上移 5px 出去，新行 320ms 从下方 5px 模糊进来。
  mode="out-in" 让两者不叠在一起 —— 叠着换会有一段"两行文字互相穿透"的
  中间态，那个瞬间两句话都读不清。
*/
.swap-enter-active {
  transition:
    transform 320ms cubic-bezier(0.25, 0.1, 0.25, 1),
    opacity 320ms cubic-bezier(0.25, 0.1, 0.25, 1),
    filter 320ms cubic-bezier(0.25, 0.1, 0.25, 1);
}

.swap-leave-active {
  transition:
    transform 180ms ease-in,
    opacity 180ms ease-in,
    filter 180ms ease-in;
}

.swap-enter-from {
  transform: translateY(5px);
  opacity: 0;
  filter: blur(4px);
}

.swap-leave-to {
  transform: translateY(-5px);
  opacity: 0;
  filter: blur(4px);
}

/* 换内容时图标单独转入：从 -40° 半尺寸转正，与文字的方向感区分开 */
.swap-enter-from .toast-icon {
  transform: rotate(-40deg) scale(0.5);
  opacity: 0;
}

/* 减少动效：保留状态变化和约 150ms 淡出，去掉位移、缩放、模糊 */
@media (prefers-reduced-motion: reduce) {
  .toast-enter-active,
  .toast-leave-active,
  .swap-enter-active,
  .swap-leave-active {
    transition: opacity 150ms linear;
  }
  .toast-enter-from,
  .toast-leave-to,
  .swap-enter-from,
  .swap-leave-to {
    transform: none;
    filter: none;
  }
  .swap-enter-from .toast-icon {
    transform: none;
    opacity: 1;
  }
  .toast-sheen {
    animation: none;
  }
  .ico-progress .spin {
    animation: none;
  }
}

/* 触屏：没有 hover，靠点按关闭；位置同样在顶部居中 */
@media (hover: none) {
  .toast-card {
    min-width: 0;
    width: calc(100vw - 24px);
    max-width: 520px;
  }
}

/* 暗色：同规则，阴影减弱、表面改用深色梯度，扫光更弱 */
@media (prefers-color-scheme: dark) {
  .toast-card {
    background: linear-gradient(180deg, #1b2130 0%, #151a26 100%);
    border-color: rgba(255, 255, 255, 0.09);
    box-shadow:
      0 16px 36px rgba(0, 0, 0, 0.45),
      0 3px 10px rgba(0, 0, 0, 0.3);
  }
  .toast-msg { color: #f1f5f9; }
  .toast-detail { color: #94a3b8; }
  .toast-action { color: #a5b4fc; }
  .toast-action:hover { background: rgba(255, 255, 255, 0.07); }
  .toast-close:hover { background: rgba(255, 255, 255, 0.08); }
  .ico-success { background: rgba(5, 150, 105, 0.18); color: #6ee7b7; }
  .ico-error   { background: rgba(220, 38, 38, 0.18); color: #fca5a5; }
  .ico-warning { background: rgba(217, 119, 6, 0.18); color: #fcd34d; }
  .ico-info,
  .ico-progress { background: rgba(79, 70, 229, 0.2); color: #a5b4fc; }
  .toast-sheen {
    background: linear-gradient(
      100deg,
      rgba(255, 255, 255, 0) 0%,
      rgba(255, 255, 255, 0.14) 50%,
      rgba(255, 255, 255, 0) 100%
    );
  }
}
</style>
