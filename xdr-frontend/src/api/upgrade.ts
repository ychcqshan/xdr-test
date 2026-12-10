import request from './request'

export function getUpgradePackages() {
    return request.get('/upgrades/packages')
}

export function saveUpgradePackage(data: any) {
    return request.post('/upgrades/packages', data)
}

/** 上传升级包（multipart），后端落盘并计算 SHA-256 */
export function uploadUpgradePackage(form: FormData) {
    return request.post('/upgrades/packages/upload', form, {
        headers: { 'Content-Type': 'multipart/form-data' },
        timeout: 300000
    })
}

/** 重新校验磁盘文件与记录的哈希是否一致 */
export function verifyUpgradePackage(id: string) {
    return request.get(`/upgrades/packages/${id}/verify`)
}

/** 灰度下发升级任务 */
export function rolloutUpgrade(id: string, agentIds: string[], percent = 100) {
    return request.post(`/upgrades/packages/${id}/rollout`, { agentIds, percent })
}

/** 任务列表 */
export function getUpgradeTasks(status?: string, limit = 50) {
    return request.get('/upgrades/tasks', { params: { status, limit } })
}

export function getPendingUpgradeTask(agentId: string) {
    return request.get(`/upgrades/tasks/pending/${agentId}`)
}

/**
 * 探针下载：先换一次性票据，再把 URL 交给浏览器原生存盘。
 * 不走 blob，大文件才有进度条与断点续传。
 */
export function getAgentDownloadTicket(platform: 'windows' | 'win7' | 'linux') {
    return request.get(`/upgrades/agent/${platform}/ticket`)
}
