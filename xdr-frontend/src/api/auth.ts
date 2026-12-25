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

/** 启用/禁用账户。status: 1 启用 / 0 禁用 */
export function updateUserStatus(id: string, status: number) {
    return request.put(`/auth/users/${id}/status`, null, { params: { status } })
}

/** 修改用户基本信息（不含登录名与口令） */
export function updateUser(id: string, data: Record<string, any>) {
    return request.put(`/auth/users/${id}`, data)
}

/** 删除用户（服务端逻辑删除，历史记录里的处置人仍可回溯） */
export function deleteUser(id: string) {
    return request.delete(`/auth/users/${id}`)
}
