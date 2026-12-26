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

/**
 * 某个事件下的全部明细告警。
 *
 * 归并键是 agent + threatType + title 三列组合，库里没有"事件 id"这种东西，
 * 所以三个参数平铺传，不做自制分隔符拼接 —— 标题里的逗号、竖线、中文标点
 * 会让任何分隔符方案都有歧义。
 *
 * 必须把当前筛选条件一起带上：列表上写"出现 193 次"是在某组筛选条件下的计数，
 * 详情若不受同一条件约束，条数就对不上，用户会认为归并是假的。
 */
export function getGroupMembers(params: any) {
    return request.get('/alerts/groups/members', { params })
}

/** 按组织机构聚合的威胁排名，用于安全概览的监管视角 */
export function getAlertRankByUnit() {
    return request.get('/alerts/stats/by-unit')
}
