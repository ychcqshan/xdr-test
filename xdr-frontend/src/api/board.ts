import request from './request'

/** 看板接口返回的是服务端聚合好的 Map，前端只负责渲染，不再做二次计算 */

export interface BoardKpi {
    key: string
    label: string
    value: string | number | null
    unit: string
    note: string
    tone: 'red' | 'amber' | 'green' | 'gray'
    /** ok / empty / gap：gap 表示数据本身缺失，需要显示补充说明而不是 0 */
    dataStatus: string
}

export interface BoardVerdict {
    level: 'ALERT' | 'ATTENTION' | 'CALM'
    title: string
    text: string
    sides: { label: string; value: string }[]
    dataStatus: string
}

export interface DeptRow {
    department: string
    total: number
    high: number
    offline: number
    withOwner: number
    riskScore: number
    risk: 'HIGH' | 'MEDIUM' | 'LOW'
}

export interface ComplianceGap {
    standard: string
    item: string
    itemStatus: string
    message: string
    hostname: string
    owner: string
}

export interface EfficiencyItem {
    key: string
    label: string
    value: string | number | null
    unit?: string
    note: string
    status: string
}

export interface ManageBoard {
    generatedAt: string
    costMs: number
    scope: { assets: number; online: number; offline: number; alerts: number }
    verdict: BoardVerdict
    kpis: BoardKpi[]
    departments: { rows: DeptRow[]; noDeptCount: number; dataStatus: string; gapReason?: string }
    compliance: {
        dataStatus: string
        total: number
        pass: number
        warn: number
        fail: number
        other: number
        rate: number | null
        coveredAgents: number
        agentTotal: number
        gaps: ComplianceGap[]
        gapReason?: string
        rateNote?: string
    }
    efficiency: { dataStatus: string; items: EfficiencyItem[] }
    events: {
        dataStatus: string
        rows: { time: string; level: string; title: string; hostname: string; agentId: string; state: string }[]
        gapReason?: string
    }
    decisions: {
        dataStatus: string
        rows: { title: string; tag: string; tone: string; detail: string; actions: string[] }[]
        gapReason?: string
    }
}

export interface OpsBoard {
    generatedAt: string
    costMs: number
    shift: {
        name: string
        progress: number
        elapsedMinutes: number
        remainMinutes: number
        stats: { label: string; value: string; tone: string }[]
        dataStatus: string
    }
    queue: {
        dataStatus: string
        total: number
        rows: {
            priority: string
            level: string
            hostname: string
            agentId: string
            title: string
            threatType: string
            time: string
            status: string
            alertId: string
        }[]
        gapReason?: string
    }
    workbench: {
        dataStatus: string
        agentId?: string
        hostname?: string
        ip?: string
        osType?: string
        osVersion?: string
        status?: string
        department?: string
        counts?: Record<string, number>
        recentAlerts?: { title: string; level: string; time: string }[]
        gapReason?: string
    }
    falsePositive: {
        dataStatus: string
        ignoredCount: number
        rows: { type: string; count: number; ignored: number; verdict: string }[]
        gapReason?: string
    }
    handover: {
        dataStatus: string
        items: { label: string; value: string; note: string }[]
    }
}

export function getManageBoard() {
    return request.get('/insight/board/manage')
}

export function getOpsBoard() {
    return request.get('/insight/board/ops')
}
