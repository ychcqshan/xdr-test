import request from './request'

export function getAlerts(params: any) {
    return request.get('/alerts', { params })
}

export function getAlertDetail(id: string) {
    return request.get(`/alerts/${id}`)
}

export function updateAlertStatus(id: string, data: any) {
    return request.put(`/alerts/${id}/status`, data)
}

export function respondToAlert(id: string, operator: string) {
    return request.post(`/alerts/${id}/respond`, null, { params: { operator } })
}

export function getAlertStats() {
    return request.get('/alerts/stats')
}

/**
 * 导出告警 CSV。
 * 必须用 responseType: 'blob' —— 否则 axios 会把文件流当文本解析，
 * 且后端出错时返回的是 JSON，前端要靠 content-type 区分（见 downloadCsv 里的判断）。
 */
export function exportAlerts(params: any) {
    return request.get('/alerts/export', { params, responseType: 'blob' })
}

/** 批量改状态。返回 { updated, skipped }，skipped 是越权或不存在的条数 */
export function batchUpdateAlertStatus(data: any) {
    return request.put('/alerts/batch-status', data)
}

/**
 * 按事件归并的告警视图。
 * 返回每组的出现次数、首末时间、活跃天数 —— 用于回答"同一问题是否反复发生"。
 * 归并在后端完成：前端聚合会破坏分页（20 条原始记录可能合成 3 组，页码全乱）。
 */
export function getAlertGroups(params: any) {
    return request.get('/alerts/groups', { params })
}

/** 按组织机构聚合的威胁排名，用于安全概览的监管视角 */
export function getAlertRankByUnit() {
    return request.get('/alerts/stats/by-unit')
}
