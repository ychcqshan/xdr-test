<template>
  <!--
    通知中心面板。

    定位策略：不用 el-popover。它会被挂在 body 上并与 el-dialog 的 z-index 打架，
    而且堆叠动画需要精确控制高度。这里自己用一个 fixed 容器，位置跟随铃铛。
  -->
  <div v-if="open" class="notice-overlay" @click.self="close">
    <section
      ref="panelEl"
      class="notice-panel"
      role="dialog"
      aria-modal="true"
      aria-label="通知中心"
      :style="panelStyle"
      tabindex="-1"
      @keydown.esc="close"
    >
      <header class="notice-head">
        <div class="notice-title-row">
          <h3>通知</h3>
          <span v-if="store.unread > 0" class="notice-count">{{ store.unread }}</span>
        </div>
        <div class="notice-head-actions">
          <button type="button" class="ghost-btn" :disabled="store.loading" @click="refresh">
            {{ store.loading ? '刷新中' : '刷新' }}
          </button>
          <button type="button" class="ghost-btn" aria-label="关闭通知中心" @click="close">
            关闭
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
      <div v-else-if="!store.items.length" class="notice-state">
        <strong>没有需要处理的事项</strong>
        <p>这里只显示未处置的严重/高危告警，以及尚未研判的检测发现。</p>
        <p class="muted">中低危告警与已处置记录在告警列表中查看。</p>
      </div>

      <!-- 列表 -->
      <transition-group v-else name="notice-row" tag="ul" class="notice-list">
        <li
          v-for="(item, i) in store.items"
          :key="item.id"
          class="notice-row"
          :class="[`lv-${(item.level || '').toLowerCase()}`, { 'is-first': i === 0 }]"
          :style="rowStyle(i)"
          tabindex="0"
          @click="go(item)"
          @keydown.enter="go(item)"
        >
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
              <span class="agent">{{ item.agentId }}</span>
            </div>
          </div>
        </li>
      </transition-group>

      <footer v-if="store.items.length" class="notice-foot">
        <!-- 截断提示：积压超出面板能承载的规模时，把用户引到能做批量处置的地方 -->
        <span v-if="store.truncated" class="foot-hint">积压较多，仅显示最近的</span>
        <button type="button" class="ghost-btn" @click="goAll">查看全部告警</button>
      </footer>
    </section>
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
 * 面板位置：桌面端右上角固定在铃铛下方。
 * 不跟随铃铛的实际坐标——顶栏高度与 padding 都是固定的，
 * 算一次比每次滚动重算更省，也不会在窗口缩放时抖动。
 */
const panelStyle = computed(() => ({ top: '64px', right: '24px' }))

/** 堆叠：最多 3 张，前两张分别露 12px，视觉上像一叠卡片 */
const VISIBLE = 3
function rowStyle(i: number) {
  if (i >= VISIBLE) return {}
  return { zIndex: String(VISIBLE - i) }
}

function levelText(l: string) {
  const m: Record<string, string> = {
    CRITICAL: '严重', HIGH: '高危', MEDIUM: '中危', LOW: '低危',
  }
  return m[String(l || '').toUpperCase()] || l || ''
}

function close() {
  emit('update:open', false)
}

async function refresh() {
  await store.refresh()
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

/**
 * 打开时立刻聚焦面板，然后再刷新数据。
 *
 * <p>顺序不能反：`await store.refresh()` 是一次真实网络请求，慢的时候几百毫秒，
 * 这段时间里面板已经可见但 Esc 收不到（keydown 只在聚焦元素及其祖先上冒泡），
 * 键盘用户会以为"这个弹层关不掉"。所以先 nextTick 聚焦，再把请求放后面。
 *
 * <p>`tabindex="-1"` 是必须的：section 默认可聚焦性为 false，光调 focus() 不生效，
 * 而且这次失败是静默的（不报错、activeElement 仍是 body）。
 */
watch(
  () => props.open,
  async (v) => {
    if (!v) return
    await nextTick()
    panelEl.value?.focus()
    await store.refresh()
  }
)

// 面板打开时锁滚动，避免背景跟着滚
watch(
  () => props.open,
  (v) => {
    document.body.style.overflow = v ? 'hidden' : ''
  }
)

onBeforeUnmount(() => {
  document.body.style.overflow = ''
})
</script>

<style scoped>
.notice-overlay {
  position: fixed;
  inset: 0;
  z-index: 3900;
  background: rgba(15, 23, 42, 0.08);
}

.notice-panel {
  position: fixed;
  /* 规格里的 344 是"看得见的宽度"。不加 border-box 时它是内容盒，
     12px 的内边距与 1px 边框会往外加，实测外框变成 370px，
     与卡片堆叠、铃铛右缘的对齐关系全都跟着偏。 */
  box-sizing: border-box;
  width: 344px;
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
  outline: none;
}

.notice-head {
  display: flex;
  align-items: center;
  justify-content: space-between;
  gap: 8px;
  padding: 4px 4px 10px;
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

/* 列表：堆叠时仅首张有深阴影，其余靠偏移露边形成层次 */
.notice-list {
  list-style: none;
  margin: 0;
  padding: 0;
  overflow-y: auto;
  display: flex;
  flex-direction: column;
  gap: 8px;
}

.notice-row {
  display: flex;
  gap: 10px;
  padding: 10px;
  border-radius: 16px;
  border: 1px solid rgba(214, 219, 227, 0.9);
  background: #fff;
  cursor: pointer;
  transition: transform 180ms ease, box-shadow 180ms ease, border-color 180ms ease;
  box-shadow: 0 2px 6px rgba(17, 24, 39, 0.04);
}

.notice-row:hover {
  transform: translateY(-1px);
  border-color: rgba(199, 210, 254, 0.95);
  box-shadow: 0 10px 22px rgba(17, 24, 39, 0.08);
}

.notice-row:focus-visible {
  outline: 2px solid var(--tone-indigo, #4f46e5);
  outline-offset: 2px;
}

.notice-row.is-first {
  box-shadow: 0 12px 26px rgba(17, 24, 39, 0.1);
}

/* 32 头像与 32 高按钮保持同心：这里头像即左侧圆形色标 */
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
  font-size: 13px;
  line-height: 18px;
  font-weight: 600;
  color: var(--text-primary, #0f172a);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.notice-time {
  flex: 0 0 auto;
  font-size: 11.5px;
  color: var(--text-light, #94a3b8);
}

/* 正文最多 3 行 */
.notice-summary {
  margin: 2px 0 0;
  font-size: 12.5px;
  line-height: 18px;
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
}

.foot-hint {
  margin-right: auto;
  font-size: 11.5px;
  color: var(--tone-amber, #d97706);
}

.notice-row-enter-active,
.notice-row-leave-active {
  transition: opacity 220ms ease, transform 220ms ease;
}

.notice-row-enter-from,
.notice-row-leave-to {
  opacity: 0;
  transform: translateY(-6px);
}

@media (prefers-reduced-motion: reduce) {
  .notice-row,
  .notice-row-enter-active,
  .notice-row-leave-active {
    transition: opacity 150ms linear;
  }
  .notice-row:hover { transform: none; }
  .spinner { animation-duration: 2s; }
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
  .notice-row {
    background: rgba(255, 255, 255, 0.03);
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
}
</style>
