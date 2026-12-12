import request from './request'

export function getBaselines(params: any) {
    return request.get('/baselines', { params })
}

/** 启动基线学习，后端路径为 /baselines/{agentId}/{type}/learn */
export function startLearning(agentId: string, type: string, durationHours = 24) {
    return request.post(`/baselines/${agentId}/${type}/learn`, null, {
        params: { durationHours }
    })
}

/**
 * 立即完结学习并成稿。
 * 返回真实结果：rounds 采样轮次、sampled 收进来的项数、kept 成稿条数、reason 未成稿原因。
 */
export function completeLearning(agentId: string, type: string) {
    return request.post(`/baselines/${agentId}/${type}/learn/complete`)
}

/** 学习进度：已采样轮次、累计项数、到期时间 */
export function getLearningProgress(agentId: string, type: string) {
    return request.get(`/baselines/${agentId}/${type}/learning`)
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

/**
 * 把某台终端的生效基线提升为全网模板。
 * 之后没建本地基线的终端会自动按模板比对，首次上报时落地一条本地基线。
 */
export function promoteToTemplate(baselineId: string) {
    return request.post(`/baselines/${baselineId}/promote`)
}

/** 当前全网模板列表 */
export function getTemplates() {
    return request.get('/baselines/templates')
}

/** 取消某类型的全网模板（终端已落地的本地基线保留） */
export function removeTemplate(type: string) {
    return request.delete(`/baselines/templates/${type}`)
}

/** 手动新增基线项 */
export function addManualItem(agentId: string, type: string, item: Record<string, any>) {
    return request.post(`/baselines/${agentId}/${type}/items/manual`, item)
}
