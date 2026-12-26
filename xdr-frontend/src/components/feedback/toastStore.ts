import { ref } from 'vue'

/**
 * Toast 队列。
 *
 * <h3>为什么自己维护队列，而不是直接用 ElMessage</h3>
 * ElMessage 的样式由 Element Plus 内部 CSS 变量控制，做"顶部居中 / 40 高 / 16 圆角 /
 * 白面渐变 / 双层阴影 / 500ms 落场 / 900ms 扫光 / 悬停暂停计时"这一整套需要覆盖
 * 十几处 !important，而且 Element 升级就会失效。自带一个几十行的队列反而更稳。
 *
 * <h3>为什么要有 ElMessage 降级</h3>
 * request.ts 的拦截器是全站错误提示的唯一兜底。如果这套新组件因为任何原因没挂载
 * （挂载失败、被路由外的异常打断、测试环境没包含容器），全站就变成"哪儿都不报错"——
 * 这是最坏的一种故障：用户点了没反应，控制台也没提示。
 * 所以 toast 必须在**容器未挂载时自动退回 ElMessage**，见 toast()。
 */

/**
 * 四种形态。
 *
 * <p>`progress` 是"耗时工作正在进行中"：它不是一次通知，而是一个**会变成结果的占位**。
 * 所以它默认不自动关闭（duration=0），必须由调用方用同一个 key 调 settle()/notify 收尾。
 * 忘了收尾的 progress 会一直挂着——这是刻意的：一挂着就能看见漏了，
 * 比"3 秒后自己消失、用户以为成功了"安全得多。
 */
export type ToastType = 'success' | 'error' | 'warning' | 'info' | 'progress'

export interface ToastAction {
    label: string
    /** 点击后执行；执行完自动关闭 */
    run: () => void
    /**
     * 是否显示"排空环 + 中心秒数"的倒计时。
     * <p>只有 Undo 这类"可用窗口正在流逝"的按钮需要。普通按钮（去看看、重试）
     * 没有时间压力，画个环只会让人以为它马上要消失。
     */
    countdown?: boolean
}

export interface ToastOptions {
    type?: ToastType
    /** 主文案 */
    message: string
    /** 可选的第二行补充说明（比如"可在告警列表中查看"） */
    detail?: string
    /** 停留时长（ms）。0 表示不自动关闭 */
    duration?: number
    /** 操作按钮，最多 1 个（Undo 之类）。存在时默认至少停留 5s */
    action?: ToastAction
    /** 同一 key 的 toast 原地换内容，而不是再堆一个 */
    key?: string
    /**
     * 入场后是否扫一次光。
     * <p><b>不能按 type 推断</b>：扫光是"这件事已经完成了"的信号，
     * 而一个 warning 色的 toast 也可能是完成态（"部分成功，3 条被跳过"）；
     * 反过来，一个还在等用户点「撤销」的 action toast 是 info/success 色但**尚未定局**，
     * 扫光会误导成"已经结束了，不用管了"。所以由调用方显式声明。
     */
    sheen?: boolean
}

export interface ToastItem extends Required<Pick<ToastOptions, 'message'>> {
    id: number
    type: ToastType
    detail: string
    duration: number
    action?: ToastAction
    key: string
    /** 剩余毫秒（悬停暂停用） */
    remain: number
    /** 计时起始时间戳 */
    startedAt: number
    /** 入场/换内容后是否扫光 */
    sheen: boolean
    /**
     * 原地换内容的版本号。每次同 key 覆写 +1。
     * <p>模板拿它当动画触发器：值变了就播一次"旧内容模糊上移出、新内容从下方进来"。
     * 不用布尔标志是因为连续换两次时布尔值不变，动画不会重播。
     */
    swapSeq: number
    /** 扫光的版本号，让同一张卡第二次完成时扫光能重播 */
    sheenSeq: number
    /** 是否处于悬停/聚焦暂停态（排空环据此停下） */
    paused: boolean
}

const MAX_VISIBLE = 3
/** Status 3–5s；带 Action 至少 5s；progress 0 = 不自动关闭 */
const DEFAULT_DURATION: Record<ToastType, number> = {
    success: 3200,
    info: 3600,
    warning: 4500,
    error: 5000,
    progress: 0,
}

/**
 * 带按钮的 toast 在弹窗打开时最多排队等多久。
 * <p>超过就直接丢弃——「撤销」这类操作的可用窗口本来就很短，
 * 等弹窗关掉才冒出一个迟到 10 秒的撤销按钮，比没有更糟：
 * 用户会以为现在还能撤回，点下去却什么都没变。
 */
const ACTION_QUEUE_TTL = 6000

interface PendingAction {
    opts: ToastOptions
    at: number
}

const pendingActions: PendingAction[] = []
let modalWatcher: MutationObserver | null = null

export const toasts = ref<ToastItem[]>([])
/** 容器是否已挂载。未挂载时所有 toast 走 ElMessage 降级 */
export const mounted = ref(false)

let seq = 0
/** 每个 toast 的自动关闭定时器，id -> timer */
const timers = new Map<number, number>()

function clearTimer(id: number) {
    const t = timers.get(id)
    if (t !== undefined) {
        window.clearTimeout(t)
        timers.delete(id)
    }
}

function schedule(item: ToastItem, delay: number) {
    clearTimer(item.id)
    if (delay <= 0) return
    item.startedAt = Date.now()
    item.remain = delay
    timers.set(item.id, window.setTimeout(() => remove(item.id), delay))
}

export function remove(id: number) {
    clearTimer(id)
    const i = toasts.value.findIndex((t) => t.id === id)
    if (i >= 0) toasts.value.splice(i, 1)
}

/** 指针悬停：暂停计时，并记录剩余时间 */
export function pause(id: number) {
    const item = toasts.value.find((t) => t.id === id)
    if (!item) return
    item.paused = true
    const t = timers.get(id)
    if (t === undefined) return
    clearTimer(id)
    item.remain = Math.max(0, item.remain - (Date.now() - item.startedAt))
}

/** 移开指针：按剩余时间继续 */
export function resume(id: number) {
    const item = toasts.value.find((t) => t.id === id)
    if (!item) return
    item.paused = false
    if (item.duration <= 0) return
    if (item.remain <= 0) {
        remove(id)
        return
    }
    schedule(item, item.remain)
}

/**
 * 显示一个 toast。
 *
 * <p><b>容器未挂载时自动降级到 ElMessage</b>——这是全站错误提示的保命线，
 * 见文件头注释。降级分支里做动态 import 而不是顶层 import，
 * 是为了让这段代码在 Element 未就绪时也不会抛错。
 */
/**
 * 是否有关闭态的模态框正在显示。
 *
 * <p>Element Plus 的弹窗渲染成 `.el-overlay`，层级 2004；toast 在 top layer 之上，
 * 所以它会**压住模态框**。一个带「撤销」按钮的 toast 压在模态框上，
 * 用户点遮罩想关闭弹窗时可能正好点到它，触发一次毫无预期的操作。
 *
 * <p>判据只看"可见的 .el-overlay"，不区分是 dialog 还是 drawer（drawer 同族类名）。
 * 不用 getComputedStyle 判 visibility（成本高、且 MutationObserver 回调里会强制重排），
 * Element 关闭后会把节点移出 DOM，查不到即是没开。
 */
function hasOpenModal(): boolean {
    if (typeof document === 'undefined') return false
    return !!document.querySelector('.el-overlay:not([style*="display: none"])')
}

/** 弹窗全部关闭时，把排队中的操作型 toast 放出来 */
function flushPendingActions() {
    if (!pendingActions.length || hasOpenModal()) return
    const now = Date.now()
    while (pendingActions.length) {
        const p = pendingActions.shift()
        if (!p) break
        if (now - p.at > ACTION_QUEUE_TTL) continue // 过期丢弃，不补发迟到的撤销
        push(p.opts)
    }
}

/**
 * 监听弹窗关闭：只在有排队项时才挂观察器，排空后自己摘掉。
 * <p>常驻一个 body 级 MutationObserver 代价不小（每次 DOM 变化都回调），
 * 而"有排队项"的场景极少，所以按需挂载。
 */
function ensureModalWatcher() {
    if (modalWatcher || typeof MutationObserver === 'undefined') return
    modalWatcher = new MutationObserver(() => {
        if (hasOpenModal()) return
        flushPendingActions()
        if (!pendingActions.length) {
            modalWatcher?.disconnect()
            modalWatcher = null
        }
    })
    modalWatcher.observe(document.body, { childList: true, subtree: true })
}

export function toast(opts: ToastOptions): number {
    const type = opts.type || 'info'
    const duration =
        opts.duration !== undefined
            ? opts.duration
            : opts.action
              ? Math.max(DEFAULT_DURATION[type], 5000)
              : DEFAULT_DURATION[type]

    if (!mounted.value) {
        fallback(opts, type)
        return -1
    }

    // 带按钮的 toast 在弹窗打开时延后：见 hasOpenModal 的说明。
    // 纯状态型 toast 不受影响——它没有可点的东西，压在上面也不会误触。
    if (opts.action && hasOpenModal()) {
        pendingActions.push({ opts, at: Date.now() })
        ensureModalWatcher()
        return -1
    }

    return push(opts, type, duration)
}

/** 真正入队。与 toast() 分开，好让排队放行时复用同一段逻辑 */
function push(opts: ToastOptions, type?: ToastType, duration?: number): number {
    const t = type || opts.type || 'info'
    const d =
        duration !== undefined
            ? duration
            : opts.duration !== undefined
              ? opts.duration
              : opts.action
                ? Math.max(DEFAULT_DURATION[t], 5000)
                : DEFAULT_DURATION[t]

    // 同 key 原地换内容：连续点两次"导出"不该堆两个一模一样的提示；
    // progress → result 也必须落在同一张卡上，否则"在此处变成结果"就变成"另开一张"。
    if (opts.key) {
        const exist = toasts.value.find((x) => x.key === opts.key)
        if (exist) {
            clearTimer(exist.id)
            const typeChanged = exist.type !== t
            const textChanged =
                exist.message !== opts.message || (opts.detail || '') !== exist.detail
            exist.type = t
            exist.message = opts.message
            exist.detail = opts.detail || ''
            exist.action = opts.action
            exist.duration = d
            exist.remain = d
            exist.paused = false
            // 只在内容/形态真的变了时推进版本号，避免"设为同样的文案"白播一次动画
            if (typeChanged || textChanged) exist.swapSeq++
            // 扫光由调用方声明；未声明时按"这已经是结果了"判断（progress 不是结果）
            exist.sheen = opts.sheen !== undefined ? opts.sheen : t !== 'progress'
            if (exist.sheen) exist.sheenSeq++
            schedule(exist, d)
            return exist.id
        }
    }

    const item: ToastItem = {
        id: ++seq,
        type: t,
        message: opts.message,
        detail: opts.detail || '',
        duration: d,
        action: opts.action,
        key: opts.key || '',
        remain: d,
        startedAt: Date.now(),
        // 新建时的默认：progress 是"正在进行"，扫光代表"完成"，所以它不扫
        sheen: opts.sheen !== undefined ? opts.sheen : t !== 'progress',
        swapSeq: 0,
        sheenSeq: 0,
        paused: false,
    }
    toasts.value.push(item)

    // 超出可见上限时裁掉最老的：这是 toast 不是日志，堆 10 个会挡住整个页面。
    // 这里必须同时防两件事：
    //   1. toasts.value[0] 可能为 undefined（noUncheckedIndexedAccess）；
    //   2. 若 remove 因为任何原因没能真的移除，while 会变成死循环把页面卡死。
    // 所以每轮都检查长度是否真的在减少，不减少就跳出来。
    while (toasts.value.length > MAX_VISIBLE) {
        const oldest = toasts.value[0]
        if (!oldest) break
        const before = toasts.value.length
        remove(oldest.id)
        if (toasts.value.length >= before) break
    }
    schedule(item, d)
    return item.id
}

async function fallback(opts: ToastOptions, type: ToastType) {
    try {
        const { ElMessage } = await import('element-plus')
        const text = opts.detail ? `${opts.message}（${opts.detail}）` : opts.message
        // Element 没有 progress 类型。降级路径下最接近的语义是 info：
        // 它本来就是"告诉你一件事正在进行（或刚发生）"，颜色不该在降级时突然变成错误色。
        const elType = type === 'progress' ? 'info' : type
        ElMessage({ message: text, type: elType, duration: 3000 })
    } catch {
        // 连 Element 都拿不到：至少进控制台，别静默吞掉
        // eslint-disable-next-line no-console
        console.warn('[toast fallback]', opts.message)
    }
}

/** 语义快捷方法。与 ElMessage 的调用形态保持接近，方便逐处替换 */
export const notify = {
    success: (message: string, detail?: string, key?: string) =>
        toast({ type: 'success', message, detail, key }),
    error: (message: string, detail?: string, key?: string) =>
        toast({ type: 'error', message, detail, key }),
    warning: (message: string, detail?: string, key?: string) =>
        toast({ type: 'warning', message, detail, key }),
    info: (message: string, detail?: string, key?: string) =>
        toast({ type: 'info', message, detail, key }),
    /** 需要撤销等操作时用 */
    action: (opts: ToastOptions) => toast(opts),

    /**
     * 耗时工作开始。返回 key，调用方**必须**在结束时用同一个 key 调 settle()。
     *
     * <p>为什么不让调用方自己记 key：漏了 key 就变成两张卡（"进行中"永远挂着 +
     * 一张"完成"），这正是规范里要避免的"另开一张"。所以 key 由这里生成并返回。
     */
    progress(message: string, detail?: string, key?: string): string {
        const k = key || `progress:${++seq}`
        toast({ type: 'progress', message, detail, key: k, duration: 0, sheen: false })
        return k
    },

    /**
     * progress 收尾：在**同一张卡**上变成结果，约 3 秒后离开。
     * <p>失败时不扫光——扫光是"完成"的信号，失败该让人停下来看。
     */
    settle(k: string, type: 'success' | 'error' | 'warning', message: string, detail?: string) {
        toast({ type, message, detail, key: k, duration: 3000, sheen: type === 'success' })
    },

    /**
     * 可撤销操作的标准形态。
     *
     * <p>停 6 秒：Undo 的价值全在"来得及"，3 秒来不及看清写的是什么。
     * 按钮带倒计时环，让"还剩下多久"是看得见的，而不是靠猜。
     * <p>执行 Undo 后卡片不立刻消失，而是换成"已恢复"约 1.5 秒——
     * 点完就没了会让人不确定到底撤没撤。
     */
    undo(message: string, opts: { run: () => void; detail?: string; key?: string }) {
        const k = opts.key || `undo:${++seq}`
        toast({
            type: 'info',
            message,
            detail: opts.detail,
            key: k,
            duration: 6000,
            // 等待用户选择，尚未定局 —— 不扫光
            sheen: false,
            action: {
                label: '撤销',
                countdown: true,
                run: () => {
                    opts.run()
                    // 覆写同一张卡：变更已回滚，别再让「撤销」还挂在那里
                    toast({
                        type: 'success',
                        message: '已撤销',
                        key: k,
                        duration: 1500,
                        sheen: true,
                    })
                },
            },
        })
        return k
    },
}

/** 供测试与登出时清理。排队项也要清：否则登出后残留的「撤销」会在下一个弹窗关闭时冒出来 */
export function clearAll() {
    pendingActions.length = 0
    modalWatcher?.disconnect()
    modalWatcher = null
    toasts.value.slice().forEach((t) => remove(t.id))
}
