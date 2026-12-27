<template>
  <div class="download-container">
    <div class="page-header">
      <h2 class="elite-title">Agent 下载中心</h2>
      <p class="subtitle">请根据目标操作系统选择合适的探针版本进行下载安装</p>
    </div>

    <el-row :gutter="24" class="mt-6">
      <!-- Windows Agent -->
      <el-col :span="12">
        <el-card class="elite-card agent-card" shadow="hover">
          <div class="card-content">
            <div class="icon-wrapper windows-icon">
              <el-icon><Monitor /></el-icon>
            </div>
            <div class="info">
              <h3 class="agent-title">Windows 探针 (x64)</h3>
              <p class="agent-desc">支持 Windows 10/11, Windows Server 2016 及以上版本。压缩包内含配置文件、开机自启与故障重启安装脚本，双击 install-service.bat 即可完成部署。Windows 7 SP1 请下载右侧“Windows 7 专用版”（内嵌 Python 3.8，安装前需 KB2999226，命令审计与 4104 检测降级）。</p>
              <div class="meta">
                <el-tag size="small" type="info">{{ winVersion }}</el-tag>
                <span class="size">约 25 MB</span>
              </div>
            </div>
          </div>
          <template #footer>
            <div class="actions">
              <el-button type="primary" class="elite-button" :loading="downloading === 'windows'" @click="downloadAgent('windows')">
                <el-icon class="mr-1"><Download /></el-icon>
                立即下载 (ZIP)
              </el-button>
              <el-button class="elite-button secondary" @click="copyCommand('windows')">
                复制下载命令
              </el-button>
              <el-button class="elite-button secondary" :loading="downloading === 'win7'" @click="downloadAgent('win7')">
                Windows 7 专用版
              </el-button>
            </div>
          </template>
        </el-card>
      </el-col>

      <!-- Linux Agent -->
      <el-col :span="12">
        <el-card class="elite-card agent-card" shadow="hover">
          <div class="card-content">
            <div class="icon-wrapper linux-icon">
              <el-icon><Platform /></el-icon>
            </div>
            <div class="info">
              <h3 class="agent-title">Linux / 麒麟探针</h3>
              <p class="agent-desc">支持 Ubuntu 20.04+、CentOS 7+、Debian 11+、银河麒麟 V10、统信 UOS、openEuler。静态 ELF（CGO_ENABLED=0），不依赖 glibc 版本。含 x86_64 / arm64 / loongarch64 三架构，按需选用。进程链检测走 /proc 轮询，命令审计走 auditd（无 auditd 时降级为仅进程名），流量经 AF_PACKET 抓包。</p>
              <div class="meta">
                <el-tag size="small" type="info">{{ linuxVersion }}</el-tag>
                <span class="size">约 8 MB（含三架构）</span>
              </div>
            </div>
          </div>
          <template #footer>
            <div class="actions">
              <el-button type="primary" class="elite-button" :loading="downloading === 'linux'" @click="downloadAgent('linux')">
                <el-icon class="mr-1"><Download /></el-icon>
                立即下载 (ZIP)
              </el-button>
              <el-button class="elite-button secondary" @click="copyCommand('linux')">
                复制下载命令
              </el-button>
            </div>
          </template>
        </el-card>
      </el-col>
    </el-row>
  </div>
</template>

<script setup lang="ts">
import { ref } from 'vue'
import { notify } from '@/components/feedback/toastStore'
import { Download, Monitor, Platform } from '@element-plus/icons-vue'
import { getAgentDownloadTicket } from '@/api/upgrade'

const downloading = ref('')

// 探针版本号：两个平台各自独立演进，不能共用一个值。
//   Windows (Python): xdr-agent/agent/comm/comm_manager.py 的 AGENT_VERSION
//   Linux/麒麟 (Go):  xdr-agent-go/config.go 的 AgentVersion
// 曾经这里写死 'v2.3.0'，而实际 Windows 已是 2.5.2、Linux 已是 3.2.4，
// 页面上标的版本与下载到的包完全对不上，运维据此判断"装的是新版"会被误导。
const winVersion = 'v2.5.2'
const linuxVersion = 'v3.2.4'

/**
 * 先换一次性票据，再把 URL 交给浏览器做原生下载。
 *
 * 旧做法是 axios 把整个包读成 blob 再存盘：22MB 公网要 60 多秒，
 * 这期间页面没有任何下载进度，用户看到的是"下完了才弹保存框"，
 * 中途刷新还会前功尽弃。改走直链后由浏览器接管，立即出进度、内存不占、
 * 也顺带支持了浏览器的断点续传。
 */
const downloadAgent = async (os: 'windows' | 'win7' | 'linux') => {
  downloading.value = os
  try {
    const res: any = await getAgentDownloadTicket(os)
    const url = res?.data?.url
    if (!url) throw new Error('未获取到下载地址')

    const link = document.createElement('a')
    link.href = url
    link.rel = 'noopener'
    document.body.appendChild(link)
    link.click()
    link.remove()
    notify.success('已开始下载', '可在浏览器下载列表中查看进度')
  } catch (e: any) {
    notify.error('下载失败', e?.message || '网络异常')
  } finally {
    downloading.value = ''
  }
}

/** 命令里的地址取当前访问域名，避免写死 IP 后换环境就失效 */
type AgentPlatform = 'windows' | 'win7' | 'linux'

const AGENT_FILE: Record<AgentPlatform, string> = {
  windows: 'xdr-agent-win.zip',
  win7: 'xdr-agent-win7.zip',
  linux: 'xdr-agent-linux.zip'
}

// 参数直接用平台联合类型，不在运行时做「不认识的平台就当 windows」的兜底。
// 那个兜底看着安全，实际更危险：以后加了新平台按钮却忘了登记 AGENT_FILE，
// 用户会静默下载到 Windows 包，而页面毫无提示。类型约束会在编译期就报错。
const copyCommand = (platform: AgentPlatform) => {
  const base = window.location.origin
  const token = localStorage.getItem('accessToken') || '<登录后的Token>'
  const fileName = AGENT_FILE[platform]

  const cmd = `curl -L -o ${fileName} "${base}/api/v1/upgrades/agent/${platform}" -H "Authorization: Bearer ${token}"`

  navigator.clipboard.writeText(cmd).then(() => {
    // 必须提示有效期：命令里内嵌的是当前登录令牌，JWT 只有 2 小时。
    // 不说明的话，运维复制完过半天贴到终端机上执行就是 401，
    // 而 401 的表现是"下载了个 0 字节文件"或直接失败，很难联想到令牌过期。
    notify.success('下载命令已复制', '命令内含登录令牌，2 小时内有效，过期请重新复制', 'copy-cmd')
  }).catch(() => {
    notify.error('复制失败', '请手动选中命令复制', 'copy-cmd')
  })
}
</script>

<style scoped>
.download-container {
  padding: 24px;
}

.page-header {
  margin-bottom: 32px;
}

.subtitle {
  color: #64748b;
  margin-top: 8px;
  font-size: 14px;
}

.agent-card {
  height: 100%;
  display: flex;
  flex-direction: column;
}

.card-content {
  display: flex;
  align-items: flex-start;
  gap: 20px;
  padding: 10px 0;
}

.icon-wrapper {
  width: 64px;
  height: 64px;
  border-radius: 16px;
  display: flex;
  align-items: center;
  justify-content: center;
  font-size: 32px;
  flex-shrink: 0;
}

.windows-icon {
  background: rgba(59, 130, 246, 0.1);
  color: #3b82f6;
}

.linux-icon {
  background: rgba(16, 185, 129, 0.1);
  color: #10b981;
}

.info {
  flex: 1;
}

.agent-title {
  margin: 0 0 8px 0;
  font-size: 18px;
  font-weight: 600;
  color: #1e293b;
}

.agent-desc {
  color: #64748b;
  font-size: 14px;
  line-height: 1.5;
  margin: 0 0 16px 0;
}

.meta {
  display: flex;
  align-items: center;
  gap: 12px;
}

.size {
  color: #94a3b8;
  font-size: 13px;
}

.actions {
  display: flex;
  gap: 12px;
  margin-top: 16px;
  padding-top: 16px;
  border-top: 1px solid #f1f5f9;
}
</style>
