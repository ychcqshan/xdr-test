import request from './request'

export function getBaselines(params: any) {
    return request.get('/baselines', { params })
}

/** 启动基线学习，后端路径为 /baselines/{agentId}/{type}/learn */
export function startLearning(agentId: string, type: string, durationHours = 168) {
    return request.post(`/baselines/${agentId}/${type}/learn`, null, {
        params: { durationHours }
    })
}

/** 审核通过基线，后端路径为 /baselines/{agentId}/{type}/approve */
export function approveBaseline(agentId: string, type: string) {
    return request.post(`/baselines/${agentId}/${type}/approve`)
}

export function getBaselineItems(baselineId: string) {
    return request.get(`/baselines/${baselineId}/items`)
}

/** 基线统计：ACTIVE 数量、近 7 天偏差、各类型最近一次偏差 */
export function getBaselineStats(agentId: string) {
    return request.get(`/baselines/stats/${agentId}`)
}

/** 最近比对记录，用于偏差趋势与 Visual Diff */
export function getBaselineDiffs(agentId: string, type?: string, limit = 10) {
    return request.get(`/baselines/diffs/${agentId}`, { params: { type, limit } })
}

/** 克隆基线到目标 Agent */
export function copyBaseline(sourceAgentId: string, targetAgentId: string, type: string) {
    return request.post('/baselines/copy', null, {
        params: { sourceAgentId, targetAgentId, type }
    })
}

/** 手动新增基线项 */
export function addManualItem(agentId: string, type: string, item: Record<string, any>) {
    return request.post(`/baselines/${agentId}/${type}/items/manual`, item)
}
