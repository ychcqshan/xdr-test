import axios from 'axios'
import { ElMessage } from 'element-plus'
import router from '@/router'

const request = axios.create({
    baseURL: import.meta.env.VITE_API_BASE_URL || '/api/v1',
    // 默认 20s：资产详情、合规结果这类聚合查询在数据量大时会超过 10s，
    // 原先 10s 会被误判成"网络错误"。上传/导出各自在调用处单独放宽。
    timeout: 20000,
})

// 请求拦截器
request.interceptors.request.use((config) => {
    const token = localStorage.getItem('accessToken')
    if (token) {
        config.headers.Authorization = `Bearer ${token}`
    }
    return config
})

// 响应拦截器
request.interceptors.response.use(
    (response) => {
        // 二进制下载（CSV/文件流）没有 code 字段，直接返回原始响应
        if (response.config.responseType === 'blob') {
            return response
        }
        const res = response.data
        if (res.code !== 200) {
            ElMessage.error(res.message || '请求失败')
            return Promise.reject(new Error(res.message))
        }
        return res
    },
    (error) => {
        const isLoginAPI = error.config?.url?.includes('/auth/login')
        if (error.response?.status === 401 && !isLoginAPI) {
            localStorage.clear()
            router.push('/login')
            ElMessage.error('登录已过期，请重新登录')
        } else if (!isLoginAPI) {
            ElMessage.error(error.response?.data?.message || '网络错误')
        }
        return Promise.reject(error)
    }
)

export default request
