import { defineStore } from 'pinia'
import { ref, computed } from 'vue'
import request from '@/api/request'

/**
 * 通知中心状态。
 *
 * <h3>这个 store 只存"读到的通知"，不存"通知的产生"</h3>
 * 通知是服务端派生出来的视图（未处置的高危告警 + 未研判的检测发现），
 * 所以这里没有 addNotification 之类的方法——前端凭空造一条通知，
 * 会和源表脱节，用户点进去发现告警根本不存在。
 *
 * <h3>为什么未读数单独轮询</h3>
 * 顶栏红点每 60 秒问一个数字，而列表只在打开面板时拉。
 * 合成一个接口会让红点轮询每次都传 20 条完整数据（含 description 与 route），
 * 在一个 8 服务、每秒都有心跳的系统里这是纯浪费。
 */

export type NoticeKind = 'ALERT' | 'DETECTION'

export interface NoticeItem {
    /** 形如 alert:xxx / detect:xxx，前缀区分来源 */
    id: string
    kind: NoticeKind
    refId: string
    level: string
    title: string
    summary: string
    agentId: string
    time: string
    ago: string
    /** 同类事件的重复次数（服务端按 终端+标题 归并） */
    count: number
    route: string
    actionable: boolean
}

const POLL_MS = 60_000

export const useNoticeStore = defineStore('notice', () => {
    const items = ref<NoticeItem[]>([])
    const unread = ref(0)
    const alertCount = ref(0)
    const detectionCount = ref(0)
    const loading = ref(false)
    /** 首次拉取是否已完成：未完成时不要显示"暂无通知"，那会误导 */
    const loaded = ref(false)
    /** 服务端是否因积压过多而截断了扫描：为真时面板要提示去列表批量处置 */
    const truncated = ref(false)
    /** 最近一次失败原因，面板里如实展示，不要静默 */
    const lastError = ref('')

    let timer: number | null = null

    const hasUnread = computed(() => unread.value > 0)

    async function fetchUnread() {
        try {
            const res: any = await request.get('/notifications/unread')
            const d = res?.data || {}
            unread.value = Number(d.total || 0)
            alertCount.value = Number(d.alertCount || 0)
            detectionCount.value = Number(d.detectionCount || 0)
            lastError.value = ''
        } catch {
            // 红点是非关键指示器：失败就保持上一次的数字，不清零也不弹错。
            // 清零会让"确实有 3 条高危"的红点突然消失，比保留旧值更危险。
            lastError.value = '未读数获取失败'
        }
    }

    async function fetchList(limit = 20) {
        loading.value = true
        try {
            const res: any = await request.get('/notifications', { params: { limit } })
            const d = res?.data || {}
            items.value = Array.isArray(d.items) ? d.items : []
            unread.value = Number(d.unread ?? items.value.length)
            truncated.value = !!d.truncated
            lastError.value = ''
            loaded.value = true
        } catch (e: any) {
            // 这里不 ElMessage.error：拦截器已经弹过了。
            // 面板内部给出可读的失败态，比再弹一个 toast 更合适（用户正在看这个面板）。
            lastError.value = e?.message || '通知加载失败'
        } finally {
            loading.value = false
        }
    }

    /** 打开通知面板时调用：先给已有数据，再刷新 */
    async function refresh() {
        await Promise.all([fetchUnread(), fetchList()])
    }

    /**
     * 启动轮询。幂等——多次调用只保留一个定时器，
     * 否则切换页面会叠加出 N 个轮询，60 秒后同时发 N 个请求。
     */
    function startPolling() {
        if (timer !== null) return
        fetchUnread()
        timer = window.setInterval(fetchUnread, POLL_MS)
    }

    function stopPolling() {
        if (timer !== null) {
            window.clearInterval(timer)
            timer = null
        }
    }

    function reset() {
        stopPolling()
        items.value = []
        unread.value = 0
        alertCount.value = 0
        detectionCount.value = 0
        loaded.value = false
        truncated.value = false
        lastError.value = ''
    }

    return {
        items, unread, alertCount, detectionCount, loading, loaded, truncated, lastError,
        hasUnread, fetchUnread, fetchList, refresh, startPolling, stopPolling, reset,
    }
})
