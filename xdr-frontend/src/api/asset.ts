import request from './request'

export function getAssets(params: any) {
    return request.get('/assets', { params })
}

export function getAssetDetail(id: string) {
    return request.get(`/assets/${id}`)
}

export function getAssetDetails(agentId: string, startTime?: string, endTime?: string) {
    return request.get(`/assets/${agentId}/details`, { params: { startTime, endTime } })
}

/**
 * 单类型最近事件（流量 / DNS 标签页轮询专用）
 * 只查一类、只回最近 N 条：DNS 标签页每 3 秒调一次，不能拉全量详情
 */
export function getAssetEvents(agentId: string, type: 'TRAFFIC' | 'DNS' | 'USB' | 'LOGIN', limit = 100) {
    return request.get(`/assets/${agentId}/events`, { params: { type, limit } })
}

export function getTopology() {
    return request.get('/assets/topology')
}

export function getAssetStats() {
    return request.get('/assets/stats')
}

/**
 * 资产台账批量导出（CSV）
 * 与列表共用筛选条件；传 ids 则只导出勾选项
 */
export function exportAssets(params: Record<string, any>) {
    return request.get('/assets/export', {
        params,
        responseType: 'blob',
        timeout: 120000
    })
}

export function getAssetTimeline(agentId: string, timestamp?: string) {
    return request.get(`/assets/${agentId}/timeline`, { params: { timestamp } })
}

export function getIntrusionReports(agentId: string) {
    return request.get(`/assets/${agentId}/intrusion-reports`)
}

export function triggerForensics(agentId: string) {
    return request.post(`/assets/${agentId}/trigger-forensics`)
}

/**
 * 终端登记信息（单位 / 使用人 / 联系方式）
 *
 * 同一路径既是探针上报入口，也是运维页面维护入口：
 * 服务端按是否带 X-User-Id 区分——用户修改走全量覆盖并做数据权限校验，
 * 探针上报只补空字段，不会把人工修正过的值改回去。
 */
export function saveAssetUser(agentId: string, data: Record<string, any>) {
    return request.post(`/assets/${agentId}/asset-user`, data)
}
