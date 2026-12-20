import { createRouter, createWebHistory } from 'vue-router'
import type { RouteRecordRaw } from 'vue-router'

const routes: RouteRecordRaw[] = [
    {
        path: '/login',
        name: 'Login',
        component: () => import('@/views/login/LoginView.vue'),
        meta: { requiresAuth: false },
    },
    {
        path: '/',
        component: () => import('@/components/layout/AppLayout.vue'),
        redirect: '/dashboard',
        children: [
            {
                path: 'dashboard',
                name: 'Dashboard',
                component: () => import('@/views/dashboard/DashboardView.vue'),
                meta: { title: '安全概览', icon: 'Monitor' },
            },
            {
                path: 'assets',
                name: 'Assets',
                component: () => import('@/views/asset/AssetListView.vue'),
                meta: { title: '资产管理', icon: 'Platform' },
            },
            {
                path: 'assets/:id',
                name: 'AssetDetail',
                component: () => import('@/views/asset/AssetDetailView.vue'),
                meta: { title: '资产详情', icon: 'Platform', hidden: true },
            },
            {
                path: 'alerts',
                name: 'Alerts',
                component: () => import('@/views/threat/AlertListView.vue'),
                meta: { title: '威胁告警', icon: 'Warning' },
            },
            {
                path: 'baselines',
                name: 'Baselines',
                component: () => import('@/views/baseline/BaselineListView.vue'),
                meta: { title: '基线管理', icon: 'Memo' },
            },
            {
                path: 'insight',
                name: 'Insight',
                component: () => import('@/views/insight/InsightView.vue'),
                meta: { title: '智能分析', icon: 'ChatDotRound' },
            },
            {
                path: 'board/manage',
                name: 'BoardManage',
                component: () => import('@/views/board/ManageView.vue'),
                meta: { title: '管理视图', icon: 'DataBoard' },
            },
            {
                path: 'board/ops',
                name: 'BoardOps',
                component: () => import('@/views/board/OpsView.vue'),
                meta: { title: '运营视图', icon: 'Tickets' },
            },
            {
                path: 'compliance',
                name: 'Compliance',
                component: () => import('@/views/compliance/ComplianceView.vue'),
                meta: { title: '合规管理', icon: 'Stamp' },
            },
            {
                path: 'policy',
                name: 'Policy',
                component: () => import('@/views/policy/PolicyView.vue'),
                meta: { title: '策略管理', icon: 'SetUp' },
            },
            {
                path: 'upgrade',
                name: 'Upgrade',
                component: () => import('@/views/upgrade/UpgradeView.vue'),
                meta: { title: '远程升级', icon: 'Upload' },
            },
            {
                path: 'download',
                name: 'Download',
                component: () => import('@/views/download/DownloadView.vue'),
                meta: { title: '探针下载', icon: 'Download' },
            },
            {
                path: 'settings/llm',
                name: 'LlmSettings',
                component: () => import('@/views/settings/LlmView.vue'),
                meta: { title: '大模型配置', icon: 'MagicStick' },
            },
            {
                path: 'users',
                name: 'Users',
                component: () => import('@/views/user/UserView.vue'),
                meta: { title: '用户管理', icon: 'User' },
            },
        ],
    },
]

const router = createRouter({
    history: createWebHistory(),
    routes,
})


/**
 * 路由守卫：默认必须登录。
 *
 * 之前是 `to.meta.requiresAuth !== false && !token` —— 要求每个路由**显式**写
 * requiresAuth: false 才能公开。实际只在 /login 上写了，其余路由都没有这个字段，
 * 于是 `undefined !== false` 成立，逻辑上是对的；真正的漏洞是：
 *   1) 只判断 token 字符串存在，不判断它是否已过期/被拉黑，
 *      过期的旧 token 留在 localStorage 里就能一路放行到业务页面；
 *   2) 也没有校验 token 的结构，脏数据同样能过。
 * 现在改为：默认需登录，且对 token 做本地可判定的有效性检查（存在 + 未过期），
 * 真正的签名校验仍由网关负责（前端拿不到 secret，也不该拿）。
 */
const PUBLIC_PATHS = ['/login']

function decodeJwtPayload(token: string): Record<string, any> | null {
    try {
        const seg = token.split('.')
        if (seg.length !== 3) return null
        // JWT 用 base64url，需要补 padding 并替换字符
        const b64 = seg[1]!.replace(/-/g, '+').replace(/_/g, '/')
        const padded = b64 + '='.repeat((4 - (b64.length % 4)) % 4)
        const json = decodeURIComponent(
            atob(padded)
                .split('')
                .map((c) => '%' + c.charCodeAt(0).toString(16).padStart(2, '0'))
                .join('')
        )
        return JSON.parse(json)
    } catch {
        return null
    }
}

/** 本地可判定的登录态：token 存在、结构合法、未过期 */
export function isSessionValid(): boolean {
    const token = localStorage.getItem('accessToken')
    if (!token) return false
    const payload = decodeJwtPayload(token)
    if (!payload) return false
    // exp 是秒级时间戳；缺 exp 的令牌视为无效（后端一定会带）
    if (typeof payload.exp !== 'number') return false
    // 留 30 秒余量，避免"刚判断有效、请求发出时已过期"
    return payload.exp * 1000 > Date.now() + 30_000
}

/** 清理本地登录态，供守卫与请求拦截器共用 */
export function clearSession(): void {
    localStorage.removeItem('accessToken')
    localStorage.removeItem('refreshToken')
    localStorage.removeItem('username')
    localStorage.removeItem('role')
}

router.beforeEach((to) => {
    const isPublic = PUBLIC_PATHS.includes(to.path)
    const valid = isSessionValid()

    // 已登录用户访问登录页，直接送回工作台，避免"登录后又回到登录页"
    if (isPublic && valid) {
        return '/dashboard'
    }
    if (isPublic) {
        return true
    }
    if (!valid) {
        clearSession()
        // 记录来源，登录后可回跳
        return { path: '/login', query: to.fullPath === '/' ? {} : { redirect: to.fullPath } }
    }
    return true
})

export default router
