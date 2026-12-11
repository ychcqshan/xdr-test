import request from './request'

export interface ChatSession {
    id: string
    userId?: string
    title: string
    agentRole: string
    boundType?: string | null
    boundId?: string | null
    boundLabel?: string | null
    messageCount: number
    lastActiveAt?: string
    createdAt?: string
}

export interface EvidenceItem {
    status: 'ok' | 'empty' | 'failed' | 'denied'
    title: string
    source: string
    queryRef: string
    detail: string
    hits: number
    drilldown?: string | null
    time: string
}

export interface ActionItem {
    id: string
    type: string
    label: string
    risk: string
    impact: string
    needConfirm: boolean
}

export interface StepItem {
    seq: number
    label: string
    queryRef: string
    status: string
    hits: number
    costMs: number
}

export interface MessageView {
    id: string
    role: 'user' | 'assistant'
    agentRole?: string
    perspective?: string
    content: string
    answer?: string
    intent?: string
    mode?: string
    durationMs?: number
    createdAt?: string
    confidence?: number
    evidence?: EvidenceItem[]
    actions?: ActionItem[]
    steps?: StepItem[]
    followUps?: string[]
    /** 参与措辞改写的模型名（mode=hybrid 时才有） */
    llmModel?: string
    /** 模型未生效的原因：超时 / 守卫拦截 / 鉴权失败 */
    llmFallback?: string
}

export interface AgentRoleVo {
    id: string
    name: string
    perspective: string
    audience: string
    tagline: string
    scope: string
    forbidden: string
    skills: string[]
    suggestions: string[]
}

export interface PerspectiveVo {
    id: string
    name: string
    audience: string
    desc: string
    roles: string[]
}

export interface TargetVo {
    agentId: string
    hostname: string
    ipAddress: string
    osType: string
    osVersion: string
    status: string
    agentVersion?: string
    department?: string
    responsiblePerson?: string
}

export interface SkillVo {
    id: string
    name: string
    desc: string
    permission: string
    dataSource: string
    queryRef: string
    enabled: boolean
}

export function listSessions(params: { keyword?: string; role?: string; page?: number; size?: number }) {
    return request.get('/insight/chat/sessions', { params })
}

export function createSession(data: Record<string, any>) {
    return request.post('/insight/chat/sessions', data)
}

export function getSession(id: string) {
    return request.get(`/insight/chat/sessions/${id}`)
}

export function updateSession(id: string, data: Record<string, any>) {
    return request.patch(`/insight/chat/sessions/${id}`, data)
}

export function deleteSession(id: string) {
    return request.delete(`/insight/chat/sessions/${id}`)
}

/** 提问：同步返回完整回答（结论 + 依据 + 动作 + 执行过程 + 追问建议） */
export function ask(sessionId: string, data: { content: string; role?: string; boundType?: string; boundId?: string; boundLabel?: string }) {
    return request.post(`/insight/chat/sessions/${sessionId}/messages`, data)
}

export function getPerspectives() {
    return request.get('/insight/perspectives')
}

export function getAgents(perspective?: string) {
    return request.get('/insight/agents', { params: { perspective } })
}

export function getSkills() {
    return request.get('/insight/skills')
}

export function toggleSkill(id: string, enabled: boolean) {
    return request.post(`/insight/skills/${id}/toggle`, { enabled })
}

/** 关联对象候选：按主机名/IP 搜索终端，避免手工粘贴 agentId */
export function getTargets(keyword?: string) {
    return request.get('/insight/targets', { params: { keyword, size: 20 } })
}
