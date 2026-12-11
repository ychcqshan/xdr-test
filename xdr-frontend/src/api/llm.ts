import request from './request'

/** 大模型配置：密钥永远只以掩码形式回到前端，明文不出服务端 */

export interface LlmConfigView {
    enabled: boolean
    /** 三项（地址/密钥/模型）是否填齐，与启用开关无关 */
    configured: boolean
    /** 三项齐全才为 true：地址 + 密钥 + 模型名 */
    ready: boolean
    baseUrl: string
    model: string
    scope: 'wording' | 'analysis' | 'full' | string
    temperature: number
    maxTokens: number
    timeoutMs: number
    hasApiKey: boolean
    apiKeyMasked: string
    /** 服务端归一化后的真实调用地址，用来解释"我填的地址被拼成了什么" */
    endpoint: string
    source: 'db' | 'env' | string
    updatedBy: string
    lastTestAt: string
    lastTestOk: boolean
    lastTestMsg: string
    missing: string[]
}

export interface LlmStatus {
    enabled: boolean
    ready: boolean
    mode: 'rule' | 'hybrid'
    model: string
    scope: string
}

export interface LlmTestResult {
    ok: boolean
    ms: number
    message: string
    reply: string
    endpoint: string
    model: string
}

export function getLlmConfig() {
    return request.get('/insight/llm/config').then((r: any) => r.data as LlmConfigView)
}

export function saveLlmConfig(data: Record<string, any>) {
    return request.put('/insight/llm/config', data).then((r: any) => r.data as LlmConfigView)
}

export function testLlm(data: Record<string, any> = {}) {
    return request.post('/insight/llm/test', data).then((r: any) => r.data as LlmTestResult)
}

export function getLlmStatus() {
    return request.get('/insight/llm/status').then((r: any) => r.data as LlmStatus)
}
