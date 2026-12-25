import axios from 'axios'
import router, { clearSession } from '@/router'
import { notify } from '@/components/feedback/toastStore'

/**
 * 全站错误提示的唯一出口。
 *
 * <h3>为什么两种提示并存，而不是直接换掉 ElMessage</h3>
 * 这个拦截器是"任何请求失败时唯一的兜底提示"。一旦新的 toast 组件因为任何原因
 * 没挂载（挂载顺序、被异常打断、某个入口没包含 App.vue），全站就变成
 * "点了没反应、也没有任何报错"——这是最难排查的一类故障。
 *
 * 所以这里刻意保留 ElMessage 作为降级：`notify.error` 内部会在容器未挂载时
 * 自动 fallback 到 ElMessage（见 toastStore.ts 的 toast()）。
 * 也就是说这行代码在两种情况下都一定会有提示，只是长相不同。
 */
function errorTip(message: string) {
    notify.error(message)
}

const API_BASE = import.meta.env.VITE_API_BASE_URL || '/api/v1'

const request = axios.create({
    baseURL: API_BASE,
    // 默认 45s：资产详情、合规结果这类聚合查询在数据量大时会超过 10s；
    // 接入大模型后单轮回答还要叠加模型耗时（服务端上限 40s），20s 会被误判成"网络错误"。
    timeout: 45000,
})

// 请求拦截器
request.interceptors.request.use((config) => {
    const token = localStorage.getItem('accessToken')
    if (token) {
        config.headers.Authorization = `Bearer ${token}`
    }
    return config
})

/**
 * 用 refreshToken 换新 accessToken。
 * 走裸 axios，不能走 request 实例——否则刷新接口自身 401 会再次进入本拦截器造成递归。
 * 并发失败时共享同一个 Promise，避免多请求同时刷新把令牌轮换掉。
 */
let refreshingPromise: Promise<string> | null = null

function refreshAccessToken(): Promise<string> {
    if (!refreshingPromise) {
        const rt = localStorage.getItem('refreshToken')
        if (!rt) return Promise.reject(new Error('无刷新令牌'))
        refreshingPromise = axios
            .post(`${API_BASE}/auth/refresh`, { refreshToken: rt })
            .then((resp) => {
                const body = resp.data
                const data = body?.data
                if (body?.code !== 200 || !data?.accessToken) {
                    throw new Error(body?.message || '刷新令牌失败')
                }
                localStorage.setItem('accessToken', data.accessToken)
                if (data.refreshToken) localStorage.setItem('refreshToken', data.refreshToken)
                return data.accessToken as string
            })
            .finally(() => {
                refreshingPromise = null
            })
    }
    return refreshingPromise
}

function forceLogout() {
    // 只清登录相关键，不 localStorage.clear()：清全量会连带清掉用户的界面偏好
    clearSession()
    if (router.currentRoute.value.path !== '/login') {
        router.push('/login')
    }
    // 会话失效是"需要用户行动"的事件（重新登录），用 warning 而非 error：
    // 红色错误会让人以为系统坏了，而这里其实是正常的令牌到期。
    // key 固定，避免并发 3 个请求同时 401 时堆出 3 个一样的提示。
    notify.warning('登录已过期，请重新登录', undefined, 'session-expired')
}

// 响应拦截器
request.interceptors.response.use(
    (response) => {
        // 二进制下载（CSV/文件流）没有 code 字段，直接返回原始响应
        if (response.config.responseType === 'blob') {
            return response
        }
        const res = response.data
        if (res.code !== 200) {
            // 同一条错误重复出现时（比如列表页三个接口一起失败）用固定 key 原地换内容，
            // 不堆三张一模一样的卡片
            errorTip(res.message || '请求失败')
            return Promise.reject(new Error(res.message))
        }
        return res
    },
    async (error) => {
        const url: string = error.config?.url || ''
        const isLoginAPI = url.includes('/auth/login')
        const isRefreshAPI = url.includes('/auth/refresh')

        // accessToken 只有 2 小时，401 时先用 refreshToken 续期并重放原请求，
        // 续不上再登出。此前没有这一步，用户每 2 小时就会被强制踢回登录页。
        if (error.response?.status === 401 && !isLoginAPI && !isRefreshAPI) {
            const cfg = error.config || {}
            if (!cfg._retried) {
                cfg._retried = true
                try {
                    const token = await refreshAccessToken()
                    cfg.headers = cfg.headers || {}
                    cfg.headers.Authorization = `Bearer ${token}`
                    return request(cfg)
                } catch {
                    forceLogout()
                    return Promise.reject(error)
                }
            }
            forceLogout()
            return Promise.reject(error)
        }

        if (!isLoginAPI && !isRefreshAPI) {
            errorTip(error.response?.data?.message || '网络错误')
        }
        return Promise.reject(error)
    }
)

export default request
