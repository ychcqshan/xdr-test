<template>
  <div class="login-page">
    <div class="login-box bento-card">
      <div class="login-header">
        <div class="logo-circle">
          <el-icon size="24" color="#fff"><Checked /></el-icon>
        </div>
        <h2>XDR ELITE</h2>
        <p class="subtitle">安全管理运营中心</p>
      </div>

      <el-form :model="form" :rules="rules" ref="formRef" @submit.prevent="handleLogin" label-position="top">
        <el-form-item prop="username" label="账号登录">
          <el-input
            v-model="form.username"
            placeholder="用户名 / 身份标识"
            prefix-icon="User"
            size="large"
          />
        </el-form-item>
        <el-form-item prop="password" label="身份验证">
          <el-input
            v-model="form.password"
            type="password"
            placeholder="安全口令 / 授权码"
            prefix-icon="Lock"
            size="large"
            show-password
            @keyup.enter="handleLogin"
          />
        </el-form-item>
        
        <div class="form-actions">
          <el-button
            type="primary"
            size="large"
            :loading="loading"
            @click="handleLogin"
            class="login-btn"
          >
            安全登入系统
          </el-button>
        </div>
      </el-form>

      <div class="login-footer">
        <p>系统访问受限，仅限经授权的专业人员使用。</p>
        <p class="account-hint">账号由管理员在「用户管理」中分配</p>
      </div>
    </div>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive } from 'vue'
import { useRouter, useRoute } from 'vue-router'
import { useAuthStore } from '@/stores/auth'
import { type FormInstance } from 'element-plus'
import { notify } from '@/components/feedback/toastStore'
import { User, Lock, Checked } from '@element-plus/icons-vue'

const router = useRouter()
const route = useRoute()
const authStore = useAuthStore()
const formRef = ref<FormInstance>()
const loading = ref(false)

const form = reactive({ username: '', password: '' })
const rules = {
  username: [{ required: true, message: '请输入身份标识', trigger: 'blur' }],
  password: [{ required: true, message: '需要进行身份验证', trigger: 'blur' }],
}

async function handleLogin() {
  const valid = await formRef.value?.validate().catch(() => false)
  if (!valid) return

  loading.value = true
  try {
    await authStore.login(form.username, form.password)
    notify.success('认证成功', '正在进入工作台')
    // 被守卫拦下来的访问带上 redirect，登录后回原页，避免每次都掉到概览页
    const redirect = typeof route.query.redirect === 'string' ? route.query.redirect : ''
    router.push(redirect && redirect.startsWith('/') ? redirect : '/dashboard')
  } catch (e: any) {
    // 后端把"用户名或密码错误"和"账号被禁用"都走 401，
    // 具体文案在响应体 message 里，优先透出真实原因，不要一律盖成"凭据不准确"
    const msg = e?.response?.data?.message || e?.message || '身份验证失败，请检查凭据'
    // 登录接口是拦截器**不弹**的唯一例外（它把 401 留给页面自己解释），
    // 所以这里必须自己提示，但用同一套外观。
    notify.error(msg, undefined, 'login-fail')
  } finally {
    loading.value = false
  }
}
</script>

<style scoped>
.login-page {
  width: 100vw;
  height: 100vh;
  display: flex;
  justify-content: center;
  align-items: center;
  background: var(--bg-color);
  position: relative;
}

.login-box {
  width: 100%;
  max-width: 440px;
  padding: 48px;
  background: white;
  border-radius: 32px;
  box-shadow: var(--shadow-elite);
  cursor: default;
  transition: transform 0.4s ease;
}

.login-box:hover {
  transform: translateY(-2px);
}

.login-header {
  text-align: center;
  margin-bottom: 40px;
}

.logo-circle {
  width: 56px;
  height: 56px;
  background: linear-gradient(135deg, #4F46E5, #3B82F6);
  border-radius: 18px;
  display: flex;
  align-items: center;
  justify-content: center;
  margin: 0 auto 16px;
  box-shadow: 0 12px 24px rgba(79, 70, 229, 0.25);
}

h2 {
  font-size: 24px;
  margin: 0;
  color: var(--text-primary);
  letter-spacing: -0.02em;
}

.subtitle {
  font-size: 13px;
  color: var(--text-light);
  margin-top: 4px;
  font-weight: 500;
}

:deep(.el-form-item__label) {
  font-weight: 700;
  font-size: 12px;
  text-transform: uppercase;
  letter-spacing: 0.05em;
  color: var(--text-muted);
  margin-bottom: 8px !important;
}

:deep(.el-input__wrapper) {
  background-color: #F1F5F9 !important;
  box-shadow: none !important;
  border-radius: 14px !important;
  padding: 4px 16px !important;
  border: 1px solid transparent !important;
  transition: all 0.2s;
}

:deep(.el-input__wrapper.is-focus) {
  background-color: white !important;
  border-color: var(--primary-color) !important;
  box-shadow: 0 0 0 4px var(--primary-glow) !important;
}

.form-actions {
  margin-top: 32px;
}

.login-btn {
  width: 100%;
}

.login-footer {
  text-align: center;
  margin-top: 32px;
  font-size: 12px;
  color: var(--text-light);
}

.account-hint {
  margin-top: 8px;
  color: var(--text-muted);
  font-family: monospace;
  background: #F8FAFC;
  padding: 4px 10px;
  border-radius: 8px;
  display: inline-block;
}
</style>
