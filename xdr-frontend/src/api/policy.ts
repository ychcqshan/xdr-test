import request from './request'

/** 策略列表。params 支持 keyword / scope / targetId / status，空串不传 */
export function getPolicies(params?: Record<string, any>) {
    return request.get('/policies', { params })
}

export function savePolicy(data: any) {
    return request.post('/policies', data)
}

export function getEffectivePolicy(agentId: string, groupId?: string) {
    return request.get(`/policies/effective/${agentId}`, { params: { groupId } })
}

export function issueCommand(data: any) {
    return request.post('/policies/commands', data)
}
