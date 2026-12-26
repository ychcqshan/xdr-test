<template>
  <div class="app-wrapper animate-fade-in">
    <!-- Sidebar (Fintech Style) -->
    <aside class="sidebar-container" :class="{ collapsed }">
      <div class="logo">
        <div class="logo-box">
          <el-icon size="20" color="#fff"><Checked /></el-icon>
        </div>
        <span class="logo-text" v-show="!collapsed">XDR ELITE</span>
      </div>

      <button
        class="collapse-btn"
        type="button"
        :title="collapsed ? '展开菜单' : '收起菜单'"
        :aria-label="collapsed ? '展开菜单' : '收起菜单'"
        @click="toggleCollapse"
      >
        <el-icon size="13">
          <Expand v-if="collapsed" />
          <Fold v-else />
        </el-icon>
      </button>

      <!-- 菜单独立滚动：侧边栏高度锁死，菜单再长也不推出视口 -->
      <div class="menu-scroll">
        <el-menu
          :default-active="activeMenu"
          :collapse="collapsed"
          :collapse-transition="false"
          router
          class="custom-menu"
          text-color="#64748b"
          active-text-color="#4F46E5"
          background-color="transparent"
        >
          <div class="menu-section">监控</div>
          <el-menu-item index="/dashboard">
            <el-icon><Monitor /></el-icon>
            <template #title><span>安全概览</span></template>
          </el-menu-item>

          <div class="menu-section">资产</div>
          <el-menu-item index="/assets">
            <el-icon><Platform /></el-icon>
            <template #title><span>资产管理</span></template>
          </el-menu-item>
          <el-menu-item index="/alerts">
            <el-icon><Warning /></el-icon>
            <template #title><span>威胁告警</span></template>
          </el-menu-item>

          <div class="menu-section">治理</div>
          <el-menu-item index="/baselines">
            <el-icon><Memo /></el-icon>
            <template #title><span>基线审计</span></template>
          </el-menu-item>
          <el-menu-item index="/policy">
            <el-icon><SetUp /></el-icon>
            <template #title><span>防护策略</span></template>
          </el-menu-item>
          <el-menu-item index="/compliance">
            <el-icon><Stamp /></el-icon>
            <template #title><span>合规建议</span></template>
          </el-menu-item>
          <el-menu-item index="/upgrade">
            <el-icon><Upload /></el-icon>
            <template #title><span>远程升级</span></template>
          </el-menu-item>
          <el-menu-item index="/download">
            <el-icon><Download /></el-icon>
            <template #title><span>探针下载</span></template>
          </el-menu-item>

          <div class="menu-section">分析</div>
          <el-menu-item index="/board/manage">
            <el-icon><DataBoard /></el-icon>
            <template #title><span>管理视图</span></template>
          </el-menu-item>
          <el-menu-item index="/board/ops">
            <el-icon><Tickets /></el-icon>
            <template #title><span>运营视图</span></template>
          </el-menu-item>
          <el-menu-item index="/insight">
            <el-icon><ChatDotRound /></el-icon>
            <template #title><span>智能问答</span></template>
          </el-menu-item>

          <div class="menu-section">系统</div>
          <el-menu-item index="/settings/llm">
            <el-icon><MagicStick /></el-icon>
            <template #title><span>大模型配置</span></template>
          </el-menu-item>
          <el-menu-item index="/users">
            <el-icon><User /></el-icon>
            <template #title><span>账户管理</span></template>
          </el-menu-item>
        </el-menu>
      </div>
    </aside>

    <!-- Main Content -->
    <div class="main-container">
      <header class="top-nav">
        <div class="nav-left">
          <el-breadcrumb separator="/">
            <el-breadcrumb-item>工作台</el-breadcrumb-item>
            <el-breadcrumb-item>{{ currentTitle }}</el-breadcrumb-item>
          </el-breadcrumb>
        </div>
        
        <div class="nav-right">
          <!--
            搜索入口。文案改成"搜索告警与终端"：它现在真的会跳到能搜的地方，
            所以不该再写"功能与命令"——那是在承诺一个还不存在的命令面板。
          -->
          <button
            type="button"
            class="search-trigger"
            aria-label="搜索告警与终端，快捷键 Ctrl 加 K"
            @click="openSearch"
          >
            <el-icon><Search /></el-icon>
            <span>搜索告警与终端...</span>
            <span class="kb-shortcut" aria-hidden="true">⌘K</span>
          </button>

          <!--
            通知铃铛：此前是 <el-badge :value="5" is-dot> 纯硬编码，
            没有点击行为、没有数据源——一个永远亮着却点不动的红点，
            比不显示更容易让人不信任整个界面。
            现在接真实未读数（未处置的严重/高危告警 + 未研判的检测发现）。
          -->
          <button
            type="button"
            class="notice-bell"
            :class="{ 'has-unread': noticeStore.hasUnread }"
            :aria-label="noticeStore.hasUnread ? `通知，${noticeStore.unread} 条待处理` : '通知'"
            @click="noticeOpen = true"
          >
            <el-icon><Bell /></el-icon>
            <span v-if="noticeStore.hasUnread" class="bell-badge">
              {{ noticeStore.unread > 99 ? '99+' : noticeStore.unread }}
            </span>
          </button>

          <NoticeCenter v-model:open="noticeOpen" />
          
          <div class="divider"></div>
          
          <el-dropdown @command="handleCommand">
            <div class="user-pill">
              <el-avatar :size="32" class="user-avatar">
                {{ username.charAt(0).toUpperCase() }}
              </el-avatar>
              <div class="user-info-text">
                <span class="username-text">{{ username }}</span>
                <span class="user-role">系统管理员</span>
              </div>
              <el-icon><ArrowDown /></el-icon>
            </div>
            <template #dropdown>
              <el-dropdown-menu class="fintech-dropdown">
                <el-dropdown-item command="profile">个人中心</el-dropdown-item>
                <el-dropdown-item command="settings">系统设置</el-dropdown-item>
                <el-dropdown-item divided command="logout" class="danger-item">安全退出</el-dropdown-item>
              </el-dropdown-menu>
            </template>
          </el-dropdown>
        </div>
      </header>

      <main class="content-viewport">
        <router-view v-slot="{ Component }">
          <transition name="page-fade" mode="out-in">
            <component :is="Component" />
          </transition>
        </router-view>
      </main>
    </div>
  </div>
</template>

<script setup lang="ts">
import { computed, onBeforeUnmount, onMounted, ref, watch } from 'vue'
import { useRoute, useRouter } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { useNoticeStore } from '@/stores/notice'
import { isSessionValid, clearSession } from '@/router'
import NoticeCenter from '@/components/feedback/NoticeCenter.vue'
import { 
  Menu as IconMenu, Platform, Warning, User, Monitor, SetUp, Search,
  Stamp, Upload, Memo, Checked, Bell, ArrowDown, Download, ChatDotRound
} from '@element-plus/icons-vue'

const route = useRoute()
const router = useRouter()
const authStore = useAuthStore()
const noticeStore = useNoticeStore()
const noticeOpen = ref(false)

/** 侧边栏折叠：只影响菜单自身宽度，右侧内容区自适应，不参与页面滚动 */
const collapsed = ref(false)
const COLLAPSE_KEY = 'xdr.sidebar.collapsed'

function toggleCollapse() {
  collapsed.value = !collapsed.value
  try {
    localStorage.setItem(COLLAPSE_KEY, collapsed.value ? '1' : '0')
  } catch { /* 隐私模式下忽略 */ }
}

onMounted(() => {
  try {
    collapsed.value = localStorage.getItem(COLLAPSE_KEY) === '1'
  } catch { /* ignore */ }
  // 守门兜底：路由守卫只在导航时触发一次，页面长时间停留时 token 可能已经过期。
  // 这里在挂载后复核一次，过期就直接回登录页，避免"看起来已登录、点什么都报错"。
  if (!isSessionValid()) {
    clearSession()
    router.replace({ path: '/login', query: { redirect: route.fullPath } })
    return
  }
  // 只有会话有效才启动轮询：否则每 60 秒都会打一次 401，
  // 拦截器随即触发 refresh → 失败 → 强制登出，形成"刚登录就被踢"的错觉
  noticeStore.startPolling()
})

/** 顶栏不受路由 meta 控制的那部分固定前缀 */
const BASE_TITLE = 'XDR 终端安全检测平台'

/**
 * 页面标题带上待处理数。
 *
 * <p>轮询 60 秒一次，而用户大部分时间不在这个标签页上。铃铛上的数字
 * 只有在切回来时才看得见，标签页标题才是"后台也能看到"的那个位置。
 * 变成 `(6) XDR 终端安全检测平台` 之后，扫一眼任务栏就知道要不要回来。
 *
 * <p>为 0 时去掉前缀、恢复原名：留一个 `(0)` 会让标题变长又没信息，
 * 而且和"没有通知"这件事在视觉上没法区分。
 */
watch(
  () => noticeStore.unread,
  (n) => {
    if (typeof document === 'undefined') return
    document.title = n > 0 ? `(${n > 99 ? '99+' : n}) ${BASE_TITLE}` : BASE_TITLE
  },
  { immediate: true }
)

onBeforeUnmount(() => {
  // 布局卸载（登出 / 跳登录页）时必须停：store 是单例，
  // 不停的话定时器会一直跑，且下次登录再叠加一个
  noticeStore.stopPolling()
  // 标题也要复原：否则登录页会一直挂着上一个账号的 "(6)"
  if (typeof document !== 'undefined') document.title = BASE_TITLE
})

// 登出时清掉未读，避免下一个账号登录瞬间看到上一个账号的红点
watch(
  () => authStore.token,
  (t) => {
    if (!t) {
      noticeStore.reset()
    }
  }
)

const activeMenu = computed(() => route.path)
const currentTitle = computed(() => (route.meta.title as string) || '')
const username = computed(() => authStore.username || 'Admin')

function handleCommand(cmd: string) {
  if (cmd === 'logout') {
    authStore.logout()
    router.push('/login')
  }
}

/**
 * 顶栏搜索。
 *
 * <h3>为什么这里是"跳过去并聚焦"，而不是就地弹命令面板</h3>
 * 本页此前是 `console.log('Open Command Palette')` —— 一个点了永远没反应的
 * 搜索框，比不显示更伤信任（用户会以为是自己不会用）。
 *
 * <p>要做成真正的命令面板（跨告警/资产即时搜索、键盘上下选择），
 * 需要一份能跨模块取数的索引，以及 5–8 个交互状态的处理，
 * 那是独立一件事，不该混在"修提示与通知"里一起塞进来。
 * 所以这一版先做真正有用的那部分：把你送到能搜的地方，并把光标放进去。
 * 这样"点搜索"有了确定的结果，而不是一句日志。
 *
 * <p>⌘K / Ctrl+K 也走同一条：快捷键按下去有反应，比按下去毫无动静好。
 */
function openSearch() {
  // 告警是"事件"的主入口，关键词框就是本页的筛选条件
  router.push({ path: '/alerts' })
  focusSearchAfterNav()
}

/**
 * 跳转后把焦点交给告警页的关键词框。
 *
 * <p>导航是异步的：立刻查 DOM 拿到的是上一页。
 *
 * <p><b>按时间重试，不按帧数。</b>踩过的坑：原来写
 * `if (tries < 20) requestAnimationFrame(tick)` —— 20 帧在 60fps 下只有 330ms，
 * 而列表页要挂载组件 + 首屏请求，往往 1 秒以后才把输入框渲染出来。
 * 于是这个函数在元素还不存在时就把自己放弃了，
 * 表现成"点了搜索、跳过去了、但光标没落进去"，而且不报任何错。
 * 改成 2.5 秒上限、每 120ms 试一次，覆盖首屏慢的情况。
 */
function focusSearchAfterNav() {
  const deadline = Date.now() + 2500
  const tick = () => {
    // 优先按类名找：FilterBar 给关键词框挂的就是 filter-keyword。
    // 兜底再用 placeholder 匹配，这样将来换列表页（字段名不同）也还能聚焦。
    const el = document.querySelector(
      '.filter-keyword input, .filter-item-wide input, input[placeholder*="关键词"]'
    ) as HTMLInputElement | null
    if (el) {
      el.focus()
      el.select?.()
      return
    }
    if (Date.now() < deadline) window.setTimeout(tick, 120)
  }
  // 先等一帧让路由切换开始，再进入轮询
  requestAnimationFrame(() => window.setTimeout(tick, 60))
}

/** ⌘K / Ctrl+K：与点击搜索框等价。只在布局挂载期间生效 */
function onGlobalKey(e: KeyboardEvent) {
  const k = e.key.toLowerCase()
  if ((e.metaKey || e.ctrlKey) && k === 'k') {
    e.preventDefault()
    openSearch()
  }
}

onMounted(() => window.addEventListener('keydown', onGlobalKey))
onBeforeUnmount(() => window.removeEventListener('keydown', onGlobalKey))
</script>

<style scoped>
.app-wrapper {
  display: flex;
  height: 100vh;
  /* 移动端 safari / 浏览器地址栏场景用 dvh，避免 100vh 比可视区高出一截 */
  height: 100dvh;
  width: 100%;
  overflow: hidden;
  background: var(--bg-color);
}

.sidebar-container {
  position: relative;
  flex: 0 0 auto;
  width: 200px;
  box-sizing: border-box;
  height: 100%;
  background: #F8FAFC;
  border-right: 1px solid rgba(226, 232, 240, 0.6);
  display: flex;
  flex-direction: column;
  z-index: 100;
  box-shadow: inset -10px 0 20px -10px rgba(0,0,0,0.02);
  transition: width 0.22s cubic-bezier(0.16, 1, 0.3, 1);
}

.sidebar-container.collapsed {
  width: 64px;
}

/* 折叠开关：浮在侧栏右边框上，不占菜单空间 */
.collapse-btn {
  position: absolute;
  top: 21px;
  right: -12px;
  width: 24px;
  height: 24px;
  display: flex;
  align-items: center;
  justify-content: center;
  padding: 0;
  border: 1px solid rgba(226, 232, 240, 0.9);
  border-radius: 50%;
  background: #fff;
  color: var(--text-muted);
  cursor: pointer;
  z-index: 110;
  box-shadow: 0 2px 6px rgba(15, 23, 42, 0.08);
  transition: all 0.18s;
}

.collapse-btn:hover {
  color: #4F46E5;
  border-color: rgba(79, 70, 229, 0.35);
  box-shadow: 0 4px 10px rgba(79, 70, 229, 0.18);
}

/* 菜单滚动容器：高度锁在侧栏内，菜单再长也只在自己这里滚 */
.menu-scroll {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  padding-bottom: 12px;
}

.logo {
  height: 64px;
  flex-shrink: 0;
  display: flex;
  align-items: center;
  gap: 10px;
  padding: 0 20px;
  overflow: hidden;
}

.sidebar-container.collapsed .logo {
  padding: 0;
  justify-content: center;
}

.logo-box {
  width: 36px;
  height: 36px;
  background: linear-gradient(135deg, #4F46E5, #3B82F6);
  border-radius: 10px;
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 8px 16px rgba(79, 70, 229, 0.2);
}

.logo-text {
  font-size: 16px;
  font-weight: 800;
  color: var(--text-primary);
  letter-spacing: -0.02em;
}

.custom-menu {
  border-right: none !important;
  padding: 0 16px;
  background: transparent;
}

/* Element Plus 折叠模式自带 64px 固定宽，交给外层容器控制 */
.custom-menu.el-menu--collapse {
  width: auto !important;
}

.sidebar-container.collapsed .custom-menu {
  padding: 0 8px;
}

.sidebar-container.collapsed :deep(.el-menu-item) {
  padding: 0 !important;
  justify-content: center;
}

/* 折叠态 Element Plus 给 tooltip 触发器留了 20px 左内边距，图标会偏右 */
.sidebar-container.collapsed :deep(.el-menu-tooltip__trigger) {
  width: 100%;
  padding: 0 !important;
  justify-content: center;
}

.sidebar-container.collapsed .menu-section {
  padding: 14px 0 10px;
  font-size: 0;
  text-align: center;
  letter-spacing: 0;
}

.sidebar-container.collapsed .menu-section::after {
  content: "";
  display: inline-block;
  width: 16px;
  height: 1px;
  background: #CBD5E1;
  vertical-align: middle;
}

.menu-section {
  padding: 18px 12px 8px;
  font-size: 11px;
  font-weight: 700;
  color: var(--text-muted);
  text-transform: uppercase;
  letter-spacing: 0.05em;
}

:deep(.el-menu-item) {
  height: 42px !important;
  line-height: 42px !important;
  margin: 2px 0 !important;
  border-radius: 12px !important;
  font-size: 13px !important;
  font-weight: 500 !important;
  transition: all 0.4s cubic-bezier(0.16, 1, 0.3, 1) !important;
  position: relative;
  overflow: hidden;
}

:deep(.el-menu-item.is-active) {
  background: white !important;
  color: #4F46E5 !important;
  font-weight: 800 !important;
  box-shadow: 0 4px 12px rgba(79, 70, 229, 0.12), 0 0 1px rgba(79, 70, 229, 0.2) !important;
}

:deep(.el-menu-item.is-active)::after {
  content: "";
  position: absolute;
  left: 0;
  top: 25%;
  height: 50%;
  width: 3px;
  background: #4F46E5;
  border-radius: 4px;
}

:deep(.el-menu-item:hover:not(.is-active)) {
  background: #F8FAFC !important;
  transform: translateX(4px);
}

.main-container {
  flex: 1;
  min-width: 0;
  min-height: 0;
  display: flex;
  flex-direction: column;
  position: relative;
}

.top-nav {
  height: 64px;
  flex-shrink: 0;
  display: flex;
  justify-content: space-between;
  align-items: center;
  padding: 0 24px;
  background: rgba(255, 255, 255, 0.8);
  backdrop-filter: blur(12px);
  border-bottom: 1px solid rgba(226, 232, 240, 0.4);
  z-index: 90;
}

.nav-right {
  display: flex;
  align-items: center;
  gap: 24px;
}

.search-trigger {
  display: flex;
  align-items: center;
  gap: 12px;
  width: 240px;
  height: 40px;
  padding: 0 16px;
  background: #F1F5F9;
  /* 改成 button 之后要显式清掉浏览器默认外观，否则会多出一圈边框与内阴影 */
  border: 1px solid transparent;
  border-radius: 12px;
  color: var(--text-muted);
  font-family: inherit;
  font-size: 13px;
  text-align: left;
  cursor: pointer;
  transition: background 0.2s, border-color 0.2s;
}

.search-trigger:hover {
  background: #E2E8F0;
}

.search-trigger:focus-visible {
  outline: 2px solid var(--tone-indigo, #4f46e5);
  outline-offset: 2px;
}

.kb-shortcut {
  margin-left: auto;
  background: white;
  padding: 2px 6px;
  border-radius: 6px;
  font-size: 10px;
  font-weight: 700;
  box-shadow: 0 2px 4px rgba(0,0,0,0.05);
}

/* 铃铛：32 高与用户头像同高，保持顶栏右侧视觉基线一致 */
.notice-bell {
  position: relative;
  width: 32px;
  height: 32px;
  padding: 0;
  border: 1px solid transparent;
  border-radius: 12px;
  background: transparent;
  color: var(--text-secondary);
  font-size: 18px;
  cursor: pointer;
  display: flex;
  align-items: center;
  justify-content: center;
  transition: background 160ms ease, border-color 160ms ease, color 160ms ease;
}

.notice-bell:hover {
  background: #F1F5F9;
  border-color: rgba(226, 232, 240, 0.9);
  color: var(--text-primary);
}

.notice-bell.has-unread {
  color: var(--tone-red, #dc2626);
}

/* 数字徽标：贴右上角但不压住铃铛本体 */
.bell-badge {
  position: absolute;
  top: -2px;
  right: -2px;
  min-width: 16px;
  height: 16px;
  padding: 0 4px;
  box-sizing: border-box;
  border-radius: 8px;
  background: var(--tone-red, #dc2626);
  color: #fff;
  font-size: 10.5px;
  font-weight: 700;
  line-height: 16px;
  text-align: center;
  border: 1.5px solid #F8FAFC;
}

.divider {
  width: 1px;
  height: 24px;
  background: #E2E8F0;
}

.user-pill {
  display: flex;
  align-items: center;
  gap: 12px;
  padding: 6px 12px;
  border-radius: 16px;
  cursor: pointer;
  transition: all 0.2s;
}

.user-pill:hover { background: #F8FAFC; }

.user-avatar {
  background: linear-gradient(135deg, #4F46E5, #3B82F6) !important;
  box-shadow: 0 4px 8px rgba(79, 70, 229, 0.2);
}

.user-info-text {
  display: flex;
  flex-direction: column;
  line-height: 1.2;
}

.username-text {
  font-size: 14px;
  font-weight: 700;
  color: var(--text-primary);
}

.user-role {
  font-size: 11px;
  color: var(--text-muted);
}

.content-viewport {
  flex: 1;
  min-height: 0;
  overflow-y: auto;
  overflow-x: hidden;
  background: var(--bg-color);
}

/* Breadcrumb Styles */
:deep(.el-breadcrumb__inner) { 
  color: var(--text-muted) !important; 
  font-size: 13px !important;
  font-weight: 500 !important;
}
:deep(.el-breadcrumb__item:last-child .el-breadcrumb__inner) { 
  color: var(--text-primary) !important; 
  font-weight: 700 !important; 
}

/* Dropdown Styles */
:deep(.fintech-dropdown) {
  border-radius: 16px !important;
  padding: 8px !important;
  box-shadow: 0 20px 40px -10px rgba(0,0,0,0.1) !important;
  border: 1px solid rgba(226, 232, 240, 0.6) !important;
}

:deep(.el-dropdown-menu__item) {
  border-radius: 8px !important;
  padding: 10px 16px !important;
  font-size: 13px !important;
  font-weight: 500 !important;
}

:deep(.el-dropdown-menu__item:hover) {
  background: #F1F5F9 !important;
  color: var(--text-primary) !important;
}

.danger-item:hover {
  background: #FEF2F2 !important;
  color: #EF4444 !important;
}

/* Page Transitions */
.page-fade-enter-active,
.page-fade-leave-active {
  transition: opacity 0.3s, transform 0.3s;
}

.page-fade-enter-from {
  opacity: 0;
  transform: translateY(10px);
}

.page-fade-leave-to {
  opacity: 0;
  transform: translateY(-10px);
}

.animate-fade-in {
  animation: fadeIn 0.4s ease-out;
}

@keyframes fadeIn {
  from { opacity: 0; }
  to { opacity: 1; }
}
</style>
