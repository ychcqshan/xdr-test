import request from './request'

export function login(username: string, password: string) {
    return request.post('/auth/login', { username, password })
}

export function logout() {
    return request.post('/auth/logout')
}

export function refreshToken(token: string) {
    return request.post('/auth/refresh', { refreshToken: token })
}

/** 后台用户列表（Admin）。params 支持 keyword / role / unit / status，空串不传 */
export function getUsers(params?: Record<string, any>) {
    return request.get('/auth/users', { params })
}

/** 创建后台用户 */
export function createUser(data: Record<string, any>) {
    return request.post('/auth/users', data)
}
