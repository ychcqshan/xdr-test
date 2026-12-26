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

// ==================== 主动研判（队列式） ====================

export interface HypothesisVo {
    statement: string
    status: 'SUPPORTED' | 'REFUTED' | 'UNVERIFIABLE'
    evidence: string
    verifiedBy: string
}

export interface TriageItemVo {
    id: string
    agentId: string
    hostName?: string
    subjectTitle: string
    priorityScore: number
    /** 分值的逐条构成，「终端有 CRITICAL 告警 +40；同类告警重复 3 次 +6」 */
    priorityBasis?: string
    riskLevel?: string
    verdict?: 'TRUE_POSITIVE' | 'FALSE_POSITIVE' | 'NEED_INFO' | null
    verdictLabel?: string
    confidence?: number | null
    /** 置信度依据，逐条：成功取数 3 份 +90；空结果 1 份 −6 */
    confidenceBasis?: string
    conclusion?: string
    evidenceChain?: string
    /** JSON 字符串，需前端 parse */
    hypotheses?: string
    actions?: string
    triageStatus: string
    disposition: string
    dispositionBy?: string
    dispositionNote?: string
    dispositionAt?: string
    triageRule?: string
    llmModel?: string
    durationMs?: number
    errorMsg?: string
    triagedAt?: string
    createdAt?: string
}

export function getTriageQueue(params: { page?: number; size?: number }) {
    return request.get('/insight/triage/queue', { params })
}

export function getTriageDetail(id: string) {
    return request.get(`/insight/triage/${id}`)
}

/** 处置：ACCEPTED 采纳 / REJECTED 驳回 / ESCALATED 升级 */
export function disposeTriage(id: string, data: { disposition: string; note?: string }) {
    return request.post(`/insight/triage/${id}/dispose`, data)
}

export function getTriageStats(days = 30) {
    return request.get('/insight/triage/stats', { params: { days } })
}

/** 手动触发扫描（不调模型，便宜） */
export function triggerTriageScan() {
    return request.post('/insight/triage/scan')
}

/** 手动触发一批研判（会调模型） */
export function triggerTriageRun() {
    return request.post('/insight/triage/run')
}
