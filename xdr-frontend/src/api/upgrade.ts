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
 * 探针下载：走后端接口而非静态目录，避免部署时漏配 nginx 导致 404
 * 返回二进制流，由调用方处理保存
 */
export function downloadAgentPackage(platform: 'windows' | 'linux') {
    return request.get(`/upgrades/agent/${platform}`, {
        responseType: 'blob',
        timeout: 300000
    })
}
