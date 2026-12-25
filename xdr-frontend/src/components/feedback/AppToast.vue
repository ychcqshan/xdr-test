<template>
  <!--
    顶部居中的 toast 栈。

    用 popover="manual" + showPopover() 进入浏览器 top layer：
    这样不必和页面里那些 z-index 上千的弹窗（el-dialog 是 2000+、
    el-select 的下拉是 3000+）抢层级，也不受任何父容器的 transform 影响。
    不支持 Popover API 的环境退回 position: fixed（见样式里的 @supports）。
  -->
  <div
    ref="hostEl"
    class="toast-host"
    popover="manual"
    role="status"
    aria-live="polite"
    aria-atomic="false"
  >
    <TransitionGroup name="toast" tag="div" class="toast-stack">
      <div
        v-for="item in toasts"
        :key="item.id"
        class="toast-card"
        :class="`is-${item.type}`"
        @mouseenter="pause(item.id)"
        @mouseleave="resume(item.id)"
      >
        <!-- 内部同心形状：左侧图标底座与卡片同圆角语义，圆角按 16-8 递减 -->
        <div class="toast-icon">
          <svg v-if="item.type === 'success'" viewBox="0 0 16 16" aria-hidden="true">
            <path d="M13.3 4.3a1 1 0 0 1 0 1.4l-6 6a1 1 0 0 1-1.4 0l-2.6-2.6a1 1 0 1 1 1.4-1.4l1.9 1.9 5.3-5.3a1 1 0 0 1 1.4 0Z" />
          </svg>
          <svg v-else-if="item.type === 'error'" viewBox="0 0 16 16" aria-hidden="true">
            <path d="M8 1.5a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13Zm0 3a.9.9 0 0 1 .9.9v3.2a.9.9 0 0 1-1.8 0V5.4A.9.9 0 0 1 8 4.5Zm0 8a1 1 0 1 1 0-2 1 1 0 0 1 0 2Z" />
          </svg>
          <svg v-else-if="item.type === 'warning'" viewBox="0 0 16 16" aria-hidden="true">
            <path d="M7.1 2.3a1 1 0 0 1 1.8 0l5.6 10.2a1 1 0 0 1-.9 1.5H2.4a1 1 0 0 1-.9-1.5L7.1 2.3ZM8 5.2a.9.9 0 0 0-.9.9v2.6a.9.9 0 0 0 1.8 0V6.1A.9.9 0 0 0 8 5.2Zm0 6a1 1 0 1 0 0-2 1 1 0 0 0 0 2Z" />
          </svg>
          <svg v-else viewBox="0 0 16 16" aria-hidden="true">
            <path d="M8 1.5a6.5 6.5 0 1 0 0 13 6.5 6.5 0 0 0 0-13Zm0 2.7a.9.9 0 0 1 .9.9v.2a.9.9 0 0 1-1.8 0v-.2a.9.9 0 0 1 .9-.9Zm0 3.2c.5 0 .9.4.9.9v3.2a.9.9 0 0 1-1.8 0V8.3c0-.5.4-.9.9-.9Z" />
          </svg>
        </div>

        <div class="toast-body">
          <div class="toast-msg">{{ item.message }}</div>
          <div v-if="item.detail" class="toast-detail">{{ item.detail }}</div>
        </div>

        <button
          v-if="item.action"
          type="button"
          class="toast-action"
          @click="runAction(item)"
        >{{ item.action.label }}</button>

        <button type="button" class="toast-close" aria-label="关闭提示" @click="remove(item.id)">
          <svg viewBox="0 0 16 16" aria-hidden="true">
            <path d="M4.3 4.3a1 1 0 0 1 1.4 0L8 6.6l2.3-2.3a1 1 0 1 1 1.4 1.4L9.4 8l2.3 2.3a1 1 0 0 1-1.4 1.4L8 9.4l-2.3 2.3a1 1 0 0 1-1.4-1.4L6.6 8 4.3 5.7a1 1 0 0 1 0-1.4Z" />
          </svg>
        </button>

        <!-- 完成时的扫光。只在入场后触发一次，不循环：循环会一直抢注意力 -->
        <span class="toast-sheen" aria-hidden="true"></span>
      </div>
    </TransitionGroup>
  </div>
</template>

<script setup lang="ts">
import { onBeforeUnmount, onMounted, ref } from 'vue'
import { toasts, mounted, remove, pause, resume, type ToastItem } from './toastStore'

const hostEl = ref<HTMLElement | null>(null)

function runAction(item: ToastItem) {
  try {
    item.action?.run()
  } finally {
    remove(item.id)
  }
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
  align-items: flex-start;
  gap: 10px;
  min-width: 280px;
  max-width: min(520px, calc(100vw - 32px));
  min-height: 40px;
  box-sizing: border-box;
  padding: 10px 12px;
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

/* 内部同心形状：外圆角 16，内圆角按 16 - 4 递减，视觉上才"对得上" */
.toast-icon {
  flex: 0 0 auto;
  width: 20px;
  height: 20px;
  margin-top: 1px;
  border-radius: 8px;
  display: flex;
  align-items: center;
  justify-content: center;
  color: #ffffff;
}

.toast-icon svg {
  width: 14px;
  height: 14px;
  fill: currentColor;
}

.is-success .toast-icon { background: var(--tone-green, #059669); }
.is-error   .toast-icon { background: var(--tone-red, #dc2626); }
.is-warning .toast-icon { background: var(--tone-amber, #d97706); }
.is-info    .toast-icon { background: var(--tone-indigo, #4f46e5); }

.toast-body {
  flex: 1 1 auto;
  min-width: 0;
}

.toast-msg {
  font-size: 13.5px;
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

.toast-action {
  flex: 0 0 auto;
  height: 24px;
  padding: 0 10px;
  border-radius: 8px;
  border: 1px solid rgba(214, 219, 227, 0.95);
  background: #ffffff;
  color: var(--tone-indigo, #4f46e5);
  font-size: 12.5px;
  font-weight: 600;
  cursor: pointer;
}

.toast-action:hover {
  background: var(--tone-indigo-soft, #eef2ff);
}

.toast-close {
  flex: 0 0 auto;
  width: 20px;
  height: 20px;
  padding: 0;
  border: 0;
  border-radius: 6px;
  background: transparent;
  color: var(--text-light, #94a3b8);
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
}

.toast-close svg {
  width: 11px;
  height: 11px;
  fill: currentColor;
}

.toast-close:hover {
  color: var(--text-secondary, #334155);
  background: rgba(15, 23, 42, 0.05);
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
}

.is-success .toast-sheen,
.is-info .toast-sheen {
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

/* 减少动效：保留状态变化，只把时长压到 150ms 的淡入淡出，不做位移与模糊 */
@media (prefers-reduced-motion: reduce) {
  .toast-enter-active,
  .toast-leave-active {
    transition: opacity 150ms linear;
  }
  .toast-enter-from,
  .toast-leave-to {
    transform: none;
    filter: none;
  }
  .toast-sheen {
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
  .toast-close {
    width: 28px;
    height: 28px;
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
  .toast-action {
    background: rgba(255, 255, 255, 0.06);
    border-color: rgba(255, 255, 255, 0.12);
    color: #a5b4fc;
  }
  .toast-close:hover { background: rgba(255, 255, 255, 0.08); }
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
