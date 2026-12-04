import { defineStore } from 'pinia'
import { ref } from 'vue'
import { login as loginApi, logout as logoutApi } from '@/api/auth'

/**
 * 读取本地缓存的用户名。
 * 早先版本把后端未返回的字段直接写进了 localStorage，会留下字符串 "undefined"，
 * 页面顶栏就会显示成「U undefined」。这里统一过滤掉这类脏值。
 */
function readCached(key: string): string {
    const v = localStorage.getItem(key) || ''
    return v === 'undefined' || v === 'null' ? '' : v
}

export const useAuthStore = defineStore('auth', () => {
    const token = ref(localStorage.getItem('accessToken') || '')
    const refreshToken = ref(localStorage.getItem('refreshToken') || '')
    const username = ref(readCached('username'))
    const role = ref(readCached('role'))

    async function login(user: string, password: string) {
        const res = await loginApi(user, password)
        const data = res.data
        token.value = data.accessToken
        refreshToken.value = data.refreshToken
        // 后端登录响应里的用户名字段是 loginName，不是 username，
        // 之前直接取 data.username 拿到 undefined，顶栏便显示成 undefined
        const name = data.loginName || data.username || data.realName || user
        username.value = name
        role.value = data.role || ''
        localStorage.setItem('accessToken', data.accessToken)
        localStorage.setItem('refreshToken', data.refreshToken)
        localStorage.setItem('username', name)
        localStorage.setItem('role', data.role || '')
    }

    async function logout() {
        try {
            await logoutApi()
        } finally {
            token.value = ''
            refreshToken.value = ''
            username.value = ''
            role.value = ''
            localStorage.clear()
        }
    }

    return { token, refreshToken, username, role, login, logout }
})
