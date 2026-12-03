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
