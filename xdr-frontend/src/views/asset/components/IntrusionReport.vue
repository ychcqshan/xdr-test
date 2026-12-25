<template>
  <div class="intrusion-report-container">
    <!-- Header Summary -->
    <div class="report-header-elite mb-6">
      <div class="header-left">
        <h3 class="flex items-center">
          <el-icon class="mr-2 text-primary"><Search /></el-icon>
          终端入侵痕迹深度排查
        </h3>
        <p class="text-muted-sm mt-1">
          通过 Agent 执行多维度取证扫描，识别隐藏的持久化、恶意进程伪装及反弹 Shell 行为。
        </p>
      </div>
      <div class="header-actions">
        <el-button 
          type="primary" 
          class="elite-button shadow-btn" 
          :loading="scanning"
          @click="handleTriggerScan"
        >
          <el-icon class="mr-1"><Pointer /></el-icon>
          立即执行深度排查
        </el-button>
      </div>
    </div>

    <!-- Loading State -->
    <div v-if="loading" class="flex flex-col items-center justify-center py-20">
      <el-skeleton :rows="5" animated />
    </div>

    <!-- Empty State -->
    <div v-else-if="!latestReport" class="empty-report-wrapper py-16">
      <el-empty description="暂无排查报告，请点击上方按钮开始扫描" />
    </div>

    <!-- Report Content -->
    <div v-else class="report-content animate__animated animate__fadeIn">
      <!-- Summary Row -->
      <div class="bento-grid-mini mb-6">
        <div class="bento-stat-card danger" v-if="latestReport.summary.foundAnomalies > 0">
          <div class="stat-value">{{ latestReport.summary.foundAnomalies }}</div>
          <div class="stat-label">发现异常项</div>
        </div>
        <div class="bento-stat-card success" v-else>
          <div class="stat-value">0</div>
          <div class="stat-label">未见异常</div>
        </div>
        <div class="bento-stat-card">
          <div class="stat-value-sm">{{ formatDate(latestReport.summary.scanTime) }}</div>
          <div class="stat-label">最后扫描时间</div>
        </div>
        <div class="bento-stat-card">
          <div class="stat-value-sm">{{ latestReport.summary.scanDuration }}</div>
          <div class="stat-label">扫描耗时</div>
        </div>
      </div>

      <el-tabs v-model="activeReportTab" class="elite-report-tabs mt-4">
        <el-tab-pane label="威胁异动追踪 (Anomalies)" name="anomalies">
          <!-- Main Analysis Grid -->
          <div class="forensic-grid">
        <!-- Persistence -->
        <div class="bento-card forensic-card">
          <div class="card-header-iconic">
            <el-icon class="icon"><Timer /></el-icon>
            <span>持久化机制 (Persistence)</span>
          </div>
          <div class="card-body-lite">
            <div v-if="persistenceList.length === 0" class="empty-sm">未发现可疑持久化</div>
            <div v-for="(item, idx) in persistenceList" :key="idx" class="forensic-item" :class="{ warning: item.isSuspicious }">
              <div class="item-main">
                <span class="type-tag">{{ item.type }}</span>
                <span class="item-name" :title="item.path">{{ item.name || item.key }}</span>
              </div>
              <div class="item-value text-muted-sm truncate">{{ item.action || item.value }}</div>
              <div v-if="item.isSuspicious" class="risk-info mt-2">
                <el-icon><Warning /></el-icon> {{ item.reason }}
                <div v-if="item.decodedCommand" class="decoded-box mt-1">
                  <strong>解码载荷:</strong> {{ item.decodedCommand }}
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Processes -->
        <div class="bento-card forensic-card">
          <div class="card-header-iconic">
            <el-icon class="icon"><Management /></el-icon>
            <span>异常进程分析 (Processes)</span>
          </div>
          <div class="card-body-lite">
            <div v-if="latestReport.processes.length === 0" class="empty-sm">未发现进程异常</div>
            <div v-for="(p, idx) in latestReport.processes" :key="idx" class="forensic-item warning">
              <div class="item-main">
                <span class="pid-tag">PID: {{ p.pid }}</span>
                <span class="item-name">{{ p.name }}</span>
              </div>
              <div class="item-value text-muted-sm">{{ p.path || p.cmdline }}</div>
              
              <!-- 核心：高阶静态哈希 -->
              <div class="hash-meta my-2" v-if="p.imphash || p.ssdeep">
                <div v-if="p.imphash" class="hash-line"><span class="hash-lbl">Imphash:</span> {{ p.imphash }}</div>
                <div v-if="p.ssdeep" class="hash-line"><span class="hash-lbl">SSDeep:</span> <span class="truncate-hash">{{ p.ssdeep }}</span></div>
              </div>

              <!-- 核心：相关加载的内存模块 -->
              <div v-if="p.loadedModules && p.loadedModules.length > 0" class="mt-2 text-xs">
                <el-popover placement="right" title="进程内存模块 (DLLs)" :width="400" trigger="hover">
                  <template #reference>
                    <el-button size="small" type="primary" link><el-icon><Cpu /></el-icon> 包含 {{ p.loadedModules.length }} 个隐蔽模块</el-button>
                  </template>
                  <div class="module-popover-content">
                    <div v-for="(m, midx) in p.loadedModules.slice(0, 10)" :key="midx" class="mb-1">
                      <div><strong class="text-xs">{{ m.name }}</strong></div>
                      <div class="text-muted-sm text-xs truncate" :title="m.path">{{ m.path }}</div>
                    </div>
                    <div v-if="p.loadedModules.length > 10" class="text-xs text-muted-sm mt-1">...等 {{ p.loadedModules.length - 10 }} 个模块</div>
                  </div>
                </el-popover>
              </div>

              <div class="risk-info mt-1">
                <el-icon><Warning /></el-icon> {{ p.reason || '可疑命令行关键词命中' }}
                <div v-if="p.decodedCommand" class="decoded-box mt-1">
                  <strong>载荷还原:</strong> {{ p.decodedCommand }}
                </div>
              </div>
            </div>
          </div>
        </div>

        <!-- Network -->
        <div class="bento-card forensic-card">
          <div class="card-header-iconic">
            <el-icon class="icon"><Connection /></el-icon>
            <span>网络连接审计 (Network)</span>
          </div>
          <div class="card-body-lite">
            <div v-if="latestReport.network.length === 0" class="empty-sm">未发现可疑网络连接</div>
            <div v-for="(n, idx) in latestReport.network" :key="idx" class="forensic-item danger">
              <div class="item-main">
                <span class="status-pill danger">REVERSE SHELL</span>
                <span class="item-name">{{ n.processName }} ({{ n.pid }})</span>
              </div>
              <div class="item-value">{{ n.localAddr }} -> {{ n.remoteAddr }}</div>
              <div class="risk-info mt-1">发现反弹 Shell 特征：交互式进程正在进行外部网络通信。</div>
            </div>
          </div>
        </div>

        <!-- File Residue -->
        <div class="bento-card forensic-card">
          <div class="card-header-iconic">
            <el-icon class="icon"><FolderOpened /></el-icon>
            <span>高危目录文件残留 (Files)</span>
          </div>
          <div class="card-body-lite">
            <div v-if="latestReport.fileResidue.length === 0" class="empty-sm">未发现近期可疑文件</div>
            <div v-for="(f, idx) in latestReport.fileResidue" :key="idx" class="forensic-item warning">
              <div class="item-main">
                <span class="ext-tag">{{ f.name.split('.').pop() }}</span>
                <span class="item-name">{{ f.name }}</span>
              </div>
              <div class="item-value text-muted-sm">{{ f.path }}</div>
              <div class="item-meta">
                <span>创建时间: {{ f.creationTime }}</span>
                <span class="ml-4">大小: {{ (f.size / 1024).toFixed(1) }} KB</span>
              </div>
            </div>
          </div>
        </div>
        </div>
      </el-tab-pane>

      <el-tab-pane label="全景资产盘点 (Raw Details)" name="details">
        <div class="forensic-grid">
          <!-- 队列 B 本地账户 -->
          <div class="bento-card forensic-card col-span-2">
            <div class="card-header-iconic">
              <el-icon class="icon"><UserFilled /></el-icon>
              <span>主机本地账号清单 (Accounts)</span>
            </div>
            <div class="card-body-lite">
              <div v-if="!latestReport.accounts?.users?.length" class="empty-sm">未提取到本地账号清单</div>
              <el-table :data="latestReport.accounts?.users || []" class="elite-table no-border-table" max-height="300">
                <el-table-column prop="Name" label="账户名">
                  <template #default="{ row }">
                    <span class="text-primary-bold">{{ row.Name }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="Enabled" label="启用状态">
                  <template #default="{ row }">
                    <el-tag :type="row.Enabled ? 'success' : 'info'" size="small">
                      {{ row.Enabled ? '已启用' : '已禁用' }}
                    </el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </div>

        <!-- 队列B 增强: System Patches & Software -->
        <div class="bento-card forensic-card col-span-2">
          <div class="card-header-iconic">
            <el-icon class="icon"><Cpu /></el-icon>
            <span>深度环境洞察与补丁清单 (Environment Forensics)</span>
          </div>
          <div class="card-body-lite grid grid-cols-2 gap-4">
            <!-- Patches -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">已安装补丁 (HotFix)</h4>
              <div v-if="!latestReport.system?.patches?.length" class="empty-sm">无需关注或无数据</div>
              <div v-for="(patch, idx) in (latestReport.system?.patches || []).slice(0, 5)" :key="'p'+idx" class="forensic-item">
                <div class="item-main">
                  <span class="type-tag text-xs font-mono font-bold">{{ patch.hotFixId }}</span>
                  <span class="item-name text-xs ml-2">{{ patch.description || 'Security Update' }}</span>
                </div>
                <div class="text-xs text-muted-sm mt-1">Installed: {{ patch.installedOn }} by {{ patch.installedBy }}</div>
              </div>
              <div v-if="(latestReport.system?.patches?.length || 0) > 5" class="text-xs text-muted-sm mt-2">
                ... 查看更多
              </div>
            </div>
            <!-- Software -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">隐蔽/潜在高危软件清单</h4>
              <div v-if="!latestReport.system?.software?.length" class="empty-sm">未发现危险装机</div>
              <div v-for="(sw, idx) in (latestReport.system?.software || []).slice(0, 5)" :key="'sw'+idx" class="forensic-item warning">
                <div class="item-main">
                  <span class="item-name text-sm">{{ sw.name }}</span>
                  <el-tag size="small" type="info" class="ml-2">{{ sw.version }}</el-tag>
                </div>
                <div class="text-xs text-muted-sm mt-1 pb-1 border-b border-gray-200">{{ sw.publisher || 'Unknown Publisher' }}</div>
              </div>
            </div>
          </div>
        </div>

        <!-- 队列 B 增强: 驻留项盘点 -->
        <div class="bento-card forensic-card col-span-2">
          <div class="card-header-iconic">
            <el-icon class="icon"><Setting /></el-icon>
            <span>系统环境驻留项 (Persistence Snapshot)</span>
          </div>
          <div class="card-body-lite grid grid-cols-2 gap-4">
            <!-- 计划任务 -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">计划任务清单 (Scheduled Tasks)</h4>
              <div v-if="!latestReport.persistence?.scheduledTasks?.length" class="empty-sm">未发现计划任务</div>
              <el-table :data="(latestReport.persistence?.scheduledTasks || [])" class="elite-table no-border-table" max-height="250">
                <el-table-column prop="name" label="任务名称" min-width="120">
                  <template #default="{ row }">
                    <span class="text-primary-bold text-xs">{{ row.name }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="action" label="执行动作" min-width="180">
                  <template #default="{ row }">
                    <span class="text-muted-sm text-xs truncate" :title="row.action">{{ row.action }}</span>
                  </template>
                </el-table-column>
              </el-table>
            </div>
            <!-- 自启面：Windows 是注册表 Run 键，Linux 是 systemd 单元。
                 两端口径完全不同，必须按 osType 切换标题与列名，
                 否则 Linux 主机上会出现「关键自启注册表」这种根本不存在的概念，
                 运维第一反应是"这数据是假的"。 -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">
                {{ isLinux ? '开机自启服务 (systemd Units)' : '关键自启注册表 (Registry Autorun)' }}
              </h4>
              <div v-if="!latestReport.persistence?.registry?.length" class="empty-sm">
                {{ isLinux ? '未发现已启用的 systemd 服务' : '未发现自启注册表项' }}
              </div>
              <el-table :data="(latestReport.persistence?.registry || [])" class="elite-table no-border-table" max-height="250">
                <el-table-column prop="key" :label="isLinux ? '类型' : '注册表键'" min-width="120">
                  <template #default="{ row }">
                    <span class="text-primary-bold text-xs truncate" :title="row.key">{{ row.key }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="value" :label="isLinux ? '服务单元 / 启动项' : '自启参数'" min-width="180">
                  <template #default="{ row }">
                    <span class="text-muted-sm text-xs truncate" :title="row.value">{{ row.value }}</span>
                    <el-tag v-if="row.isSuspicious" type="danger" size="small" class="ml-1">可疑</el-tag>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </div>
        </div>

        <!-- 队列 B 增强: 历史痕迹盘点 -->
        <div class="bento-card forensic-card col-span-2">
          <div class="card-header-iconic">
            <el-icon class="icon"><Document /></el-icon>
            <span>高危动态历史记录 (Historical Traces)</span>
          </div>
          <div class="card-body-lite grid grid-cols-2 gap-4">
            <!-- 命令执行历史 -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">近期终端执行命令审计 (Command History)</h4>
              <div v-if="!latestReport.cmdHistory?.length" class="empty-sm">暂无命令记录</div>
              <div class="log-box bg-[#1e1e1e] p-3 rounded-lg border border-gray-700 shadow-inner" style="max-height: 250px; overflow-y: auto;">
                <div v-for="(cmd, idx) in (latestReport.cmdHistory || [])" :key="'cmd'+idx" class="flex mb-1.5 leading-tight">
                  <!-- 提示符按平台切换：Linux 上显示 PS> 会让运维以为数据串了机器 -->
                  <span class="text-green-400 font-bold mr-2 text-xs font-mono shrink-0">{{ isLinux ? '$' : 'PS>' }}</span>
                  <span class="text-xs font-mono text-gray-300 break-all" :title="cmdItemText(cmd)">{{ cmdItemText(cmd) }}</span>
                </div>
              </div>
            </div>
            <!-- DNS 请求历史 -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">本地 DNS 缓存探录 (DNS Cache)</h4>
              <div v-if="!latestReport.dnsCache?.length" class="empty-sm">暂无 DNS 缓存</div>
              <el-table :data="(latestReport.dnsCache || [])" class="elite-table no-border-table" max-height="250">
                <el-table-column prop="Entry" label="解析域名" min-width="150">
                  <template #default="{ row }">
                    <span class="text-blue-600 font-mono text-xs font-bold">{{ row.Entry }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="Data" label="指向地址" min-width="120">
                  <template #default="{ row }">
                    <span class="font-mono text-xs text-gray-600">{{ row.Data }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="TimeToLive" label="TTL" width="70">
                  <template #default="{ row }">
                    <span class="text-muted-sm text-xs">{{ row.TimeToLive }}s</span>
                  </template>
                </el-table-column>
              </el-table>
            </div>
          </div>
        </div>

        <!-- Linux 专属提权面与内核态排查。
             Windows 侧没有对应概念，所以整块按 isLinux 条件渲染，
             而不是给 Windows 也画一张永远空白的卡片。 -->
        <div v-if="isLinux" class="bento-card forensic-card col-span-2">
          <div class="card-header-iconic">
            <el-icon class="icon"><Warning /></el-icon>
            <span>提权面与内核态排查 (Privilege &amp; Kernel)</span>
          </div>
          <div class="card-body-lite grid grid-cols-2 gap-4">
            <!-- 内核模块：LKM rootkit 是唯一用户态看不见的落地形态 -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">
                内核模块 (Kernel Modules)
                <el-tag v-if="suspiciousCount('kernelModules')" type="danger" size="small" class="ml-1">
                  {{ suspiciousCount('kernelModules') }} 可疑
                </el-tag>
              </h4>
              <div v-if="!latestReport.persistence?.kernelModules?.length" class="empty-sm">
                未取到内核模块列表（/proc/modules 不可读，容器内属正常）
              </div>
              <el-table :data="(latestReport.persistence?.kernelModules || []).slice(0, 40)" class="elite-table no-border-table" max-height="250">
                <el-table-column prop="name" label="模块名" min-width="140">
                  <template #default="{ row }">
                    <span :class="row.isSuspicious ? 'text-red-600 font-bold' : 'text-primary-bold'" class="text-xs">
                      {{ row.name }}
                    </span>
                  </template>
                </el-table-column>
                <el-table-column prop="refCount" label="引用" width="70" />
                <el-table-column label="判定" min-width="140">
                  <template #default="{ row }">
                    <span v-if="row.isSuspicious" class="text-xs text-red-600">{{ row.reason }}</span>
                    <span v-else class="text-xs text-muted-sm">发行版自带</span>
                  </template>
                </el-table-column>
              </el-table>
            </div>

            <!-- SUID/SGID：提权面 -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">
                SUID / SGID 提权面
                <el-tag v-if="suspiciousCount('suidFiles')" type="danger" size="small" class="ml-1">
                  {{ suspiciousCount('suidFiles') }} 可疑
                </el-tag>
              </h4>
              <div v-if="!latestReport.persistence?.suidFiles?.length" class="empty-sm">未发现 SUID/SGID 文件</div>
              <el-table :data="(latestReport.persistence?.suidFiles || []).slice(0, 40)" class="elite-table no-border-table" max-height="250">
                <el-table-column prop="path" label="路径" min-width="200" show-overflow-tooltip>
                  <template #default="{ row }">
                    <span :class="row.isSuspicious ? 'text-red-600 font-bold' : 'text-primary-bold'" class="text-xs font-mono">
                      {{ row.path }}
                    </span>
                  </template>
                </el-table-column>
                <el-table-column prop="owner" label="属主" width="80" />
                <el-table-column prop="permission" label="权限" width="70" />
              </el-table>
            </div>

            <!-- sudoers -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">
                sudo 授权面 (sudoers)
                <el-tag v-if="suspiciousCount('sudoers')" type="warning" size="small" class="ml-1">
                  {{ suspiciousCount('sudoers') }} 需确认
                </el-tag>
              </h4>
              <div v-if="!latestReport.persistence?.sudoers?.length" class="empty-sm">未找到 sudoers 配置</div>
              <el-table :data="(latestReport.persistence?.sudoers || []).slice(0, 30)" class="elite-table no-border-table" max-height="250">
                <el-table-column prop="value" label="授权条目" min-width="240" show-overflow-tooltip>
                  <template #default="{ row }">
                    <span :class="row.isSuspicious ? 'text-orange-600 font-bold' : 'text-muted-sm'" class="text-xs font-mono">
                      {{ row.value }}
                    </span>
                  </template>
                </el-table-column>
                <el-table-column prop="file" label="来源文件" min-width="140" show-overflow-tooltip />
              </el-table>
            </div>

            <!-- SSH 配置 + 爆破 -->
            <div class="env-col">
              <h4 class="text-sm font-bold mb-2 text-primary">
                SSH 登录面 (sshd_config)
                <el-tag v-if="suspiciousCount('sshConfig')" type="warning" size="small" class="ml-1">
                  {{ suspiciousCount('sshConfig') }} 需关注
                </el-tag>
              </h4>
              <div v-if="!latestReport.persistence?.sshConfig?.length" class="empty-sm">未找到 sshd_config</div>
              <el-table :data="(latestReport.persistence?.sshConfig || [])" class="elite-table no-border-table" max-height="160">
                <el-table-column prop="name" label="配置项" min-width="150" />
                <el-table-column prop="value" label="生效值" min-width="150" show-overflow-tooltip>
                  <template #default="{ row }">
                    <span :class="row.isSuspicious ? 'text-orange-600 font-bold' : 'text-muted-sm'" class="text-xs">
                      {{ row.value }}
                    </span>
                  </template>
                </el-table-column>
              </el-table>

              <h4 class="text-sm font-bold mb-2 mt-4 text-primary">
                登录爆破尝试
                <el-tag v-if="(latestReport.persistence?.loginFailures || []).length" type="danger" size="small" class="ml-1">
                  {{ (latestReport.persistence?.loginFailures || []).length }} 个来源
                </el-tag>
              </h4>
              <div v-if="!latestReport.persistence?.loginFailures?.length" class="empty-sm">
                未发现高频失败来源（阈值：同一 IP ≥ 10 次）
              </div>
              <el-table v-else :data="(latestReport.persistence?.loginFailures || [])" class="elite-table no-border-table" max-height="160">
                <el-table-column prop="sourceIp" label="来源 IP" min-width="130">
                  <template #default="{ row }">
                    <span class="text-red-600 font-mono text-xs font-bold">{{ row.sourceIp }}</span>
                  </template>
                </el-table-column>
                <el-table-column prop="failCount" label="失败次数" width="90" />
                <el-table-column prop="targetUsers" label="尝试账号" min-width="140" show-overflow-tooltip />
              </el-table>
            </div>
          </div>
        </div>

        <!-- 采集降级说明：让"没采到"与"没问题"在页面上可区分 -->
        <div v-if="(latestReport.summary?.degraded || []).length" class="bento-card forensic-card col-span-2 degraded-card">
          <div class="card-header-iconic">
            <el-icon class="icon"><Warning /></el-icon>
            <span>本次排查的能力缺口 (Degraded)</span>
          </div>
          <div class="card-body-lite">
            <p class="text-xs text-muted-sm mb-2">
              以下维度的数据未能采集。它们不代表"没有异常"，而是"无法判断"，请勿据此得出安全结论。
            </p>
            <ul class="degraded-list">
              <li v-for="(d, i) in latestReport.summary.degraded" :key="'deg'+i">{{ d }}</li>
            </ul>
          </div>
        </div>
        </div>
      </el-tab-pane>
    </el-tabs>
    </div>
  </div>
</template>

<script setup>
import { ref, onMounted, computed } from 'vue'
import { getIntrusionReports, triggerForensics } from '@/api/asset'
import { ElNotification } from 'element-plus'
import { Pointer, Timer, Management, Connection, FolderOpened, Warning, Cpu, Search, UserFilled, Setting, Document } from '@element-plus/icons-vue'

const props = defineProps({
  agentId: {
    type: String,
    required: true
  }
})

const loading = ref(false)
const scanning = ref(false)
const reports = ref([])
const activeReportTab = ref('anomalies')
const latestReport = computed(() => reports.value[0] || null)

/**
 * 判断当前报告来自 Linux 还是 Windows。
 *
 * 为什么不能只看 asset 的 osType：报告本身自带 summary.osType（探针实际运行平台），
 * 这个值比资产台账更可信——台账可能是人工录入或历史遗留的错值，
 * 而 summary.osType 是采集那一刻写死的。两者都不像时按 Windows 处理（存量占多数）。
 */
const isLinux = computed(() => {
  const t = String(latestReport.value?.summary?.osType || '').toLowerCase()
  return t === 'linux' || t === 'kylin' || t === 'uos' || t === 'euler' || t.includes('linux')
})

/** 某一类持久化项里的可疑条数，用于卡片标题上的角标 */
const suspiciousCount = (key) => {
  const list = latestReport.value?.persistence?.[key]
  if (!Array.isArray(list)) return 0
  return list.filter((it) => it?.isSuspicious).length
}

/**
 * cmdHistory 的元素类型不稳定：
 * Windows 探针回的是纯字符串数组（PowerShell / bash_history 原样输出），
 * Linux 探针回的是 {cmd, source, isSuspicious} 对象。
 * 早期直接把对象丢进模板，Vue 会渲染成 [object Object]。
 */
const cmdItemText = (item) => {
  if (item == null) return ''
  if (typeof item === 'string') return item
  return item.cmd || item.command || item.action || JSON.stringify(item)
}

// 将 persistence 字典转为统一列表显示
const persistenceList = computed(() => {
  if (!latestReport.value) return []
  const p = latestReport.value.persistence || {}
  const list = []

  if (Array.isArray(p.scheduledTasks)) {
    // Linux 的 scheduledTasks 装的是 cron 行，Windows 才是计划任务 XML，
    // 标签跟着平台走，否则运维会以为自己看错了机器。
    const label = isLinux.value ? 'cron 计划' : '计划任务'
    p.scheduledTasks.forEach(t => list.push({ ...t, type: label }))
  }
  if (Array.isArray(p.registry)) {
    // Linux 侧这个键装的是 systemd 已启用服务，不是注册表
    const label = isLinux.value ? 'systemd 服务' : '注册表'
    p.registry.forEach(r => list.push({ ...r, type: label }))
  }
  if (Array.isArray(p.wmiSubscriptions)) {
    // Linux 侧这里是 rc.local / profile.d / ld.so.preload / authorized_keys
    const label = isLinux.value ? '开机脚本/公钥' : 'WMI订阅'
    p.wmiSubscriptions.forEach(w => list.push({ ...w, type: label }))
  }
  // 新增的 Linux 维度也并入统一列表，让"持久化机制"卡片能一次看全
  if (isLinux.value) {
    const extra = {
      kernelModules: '内核模块',
      suidFiles: 'SUID 提权面',
      sudoers: 'sudo 授权',
      sshConfig: 'SSH 配置',
      loginFailures: '爆破尝试'
    }
    Object.entries(extra).forEach(([key, label]) => {
      const arr = p[key]
      if (!Array.isArray(arr)) return
      // 只把可疑项塞进"异常"卡片：正常的内核模块有 20~80 条，
      // 全列出来会把真正该看的异常淹没。完整清单在下面的专属卡片里。
      arr.filter((it) => it?.isSuspicious).forEach((it) =>
        list.push({
          ...it,
          type: label,
          // 各维度字段名不同，统一映射到卡片渲染用的 name/action 两列
          name: it.name || it.path || it.value || it.sourceIp || it.key,
          action: it.reason || it.value || ''
        })
      )
    })
  }
  return list
})

const fetchReports = async () => {
  loading.value = true
  try {
    const res = await getIntrusionReports(props.agentId)
    if (res.code === 200) {
      reports.value = res.data
    }
  } catch (err) {
    console.error('Fetch intrusion reports failed', err)
  } finally {
    loading.value = false
  }
}

const handleTriggerScan = async () => {
  scanning.value = true
  try {
    const res = await triggerForensics(props.agentId)
    
    if (res.code === 200) {
      ElNotification({
        title: '扫描指令已下发',
        message: 'Agent 正在进行深度取证排查，报告生成通常需要 30-60 秒，请稍后刷新。',
        type: 'success',
        duration: 5000
      })
      
      // 开启轮询，由于扫描较慢，我们简单等待后再刷一次
      setTimeout(fetchReports, 30000)
    }
  } catch (err) {
    // 拦截器已提示；这里只记日志，避免同一次失败弹两个提示
    console.error('下发扫描指令失败', err)
  } finally {
    scanning.value = false
  }
}

const formatDate = (dateStr) => {
  if (!dateStr) return '-'
  return new Date(dateStr).toLocaleString()
}

onMounted(fetchReports)
</script>

<style scoped>
.intrusion-report-container {
  padding: 10px;
}

.report-header-elite {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  padding: 20px;
  background: rgba(var(--el-color-primary-rgb), 0.05);
  border-radius: 12px;
  border-left: 4px solid var(--el-color-primary);
}

.header-left h3 {
  margin: 0;
  font-size: 1.25rem;
  color: #1a1a1a;
}

/* Bento Stats */
.bento-grid-mini {
  display: grid;
  grid-template-columns: repeat(auto-fit, minmax(150px, 1fr));
  gap: 16px;
}

.bento-stat-card {
  background: white;
  padding: 16px;
  border-radius: 12px;
  border: 1px solid #f0f0f0;
  box-shadow: 0 2px 8px rgba(0,0,0,0.02);
  text-align: center;
}

.bento-stat-card.danger { border-bottom: 3px solid var(--el-color-danger); }
.bento-stat-card.success { border-bottom: 3px solid var(--el-color-success); }

.stat-value { font-size: 2rem; font-weight: 800; color: #1a1a1a; }
.stat-value-sm { font-size: 1rem; font-weight: 600; padding: 10px 0; }
.stat-label { font-size: 0.8rem; color: #909399; margin-top: 4px; }

/* Forensic Grid */
.forensic-grid {
  display: grid;
  grid-template-columns: repeat(2, 1fr);
  gap: 20px;
}

.forensic-card {
  margin-bottom: 0;
  min-height: 300px;}

.card-header-iconic {
  display: flex;
  align-items: center;
  margin-bottom: 16px;
  font-weight: 700;
  font-size: 0.95rem;
  color: #303133;
}

.card-header-iconic .icon {
  font-size: 1.2rem;
  margin-right: 8px;
  color: var(--el-color-primary);
}

.card-body-lite {
  max-height: 400px;
  overflow-y: auto;
}

.forensic-item {
  padding: 12px;
  background: #f8fafc;
  border-radius: 8px;
  margin-bottom: 12px;
  border: 1px solid #edf2f7;
  transition: all 0.2s;
}

.forensic-item.warning { border-left: 4px solid var(--el-color-warning); background: #fffcf0; }
.forensic-item.danger { border-left: 4px solid var(--el-color-danger); background: #fff5f5; }

.item-main {
  display: flex;
  align-items: center;
  margin-bottom: 6px;
}

.item-name {
  font-weight: 600;
  font-size: 0.9rem;
  margin-left: 8px;
}

.type-tag, .pid-tag, .ext-tag {
  font-size: 0.7rem;
  padding: 2px 6px;
  background: #e2e8f0;
  border-radius: 4px;
  color: #4a5568;
}

.status-pill.danger {
  background: var(--el-color-danger);
  color: white;
  font-size: 0.7rem;
  padding: 2px 8px;
  border-radius: 20px;
  font-weight: 700;
}

.item-value {
  font-family: 'Fira Code', monospace;
  font-size: 0.8rem;
  color: #718096;
}

.risk-info {
  font-size: 0.8rem;
  color: var(--el-color-danger);
  display: flex;
  flex-direction: column;
}

.decoded-box {
  background: #2d3748;
  color: #a0aec0;
  padding: 8px;
  border-radius: 4px;
  font-family: monospace;
  margin-top: 5px;
  word-break: break-all;
}

.item-meta {
  font-size: 0.75rem;
  color: #a0aec0;
  margin-top: 8px;
}

.empty-sm {
  text-align: center;
  padding: 30px;
  color: #cbd5e0;
  font-size: 0.9rem;
}

/* 能力缺口卡片：用警示色底但不能像"发现异常"那样红，
   否则运维会把它当成安全问题而不是采集限制 */
.degraded-card {
  border-left: 3px solid var(--el-color-warning);
  background: rgba(var(--el-color-warning-rgb, 230, 162, 60), 0.04);
}

.degraded-list {
  margin: 0;
  padding-left: 18px;
  font-size: 12px;
  line-height: 1.9;
  color: var(--text-muted, #6b7280);
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
}

/* Hash Meta */
.hash-meta {
  background: #f1f5f9;
  padding: 6px 10px;
  border-radius: 6px;
  border-left: 2px solid #94a3b8;
}
.hash-line {
  font-family: 'Fira Code', Consolas, monospace;
  font-size: 0.7rem;
  color: #475569;
  white-space: nowrap;
}
.hash-lbl {
  font-weight: 700;
  color: #64748b;
  margin-right: 4px;
}
.truncate-hash {
  display: inline-block;
  max-width: 250px;
  overflow: hidden;
  text-overflow: ellipsis;
  vertical-align: bottom;
}

.env-col {
  display: flex;
  flex-direction: column;
}
.col-span-2 {
  grid-column: span 2;
}

:deep(.elite-report-tabs .el-tabs__item) {
  font-size: 15px;
  font-weight: 700;
}

/* Animations */
.animate__animated {
  animation-duration: 0.5s;
}
</style>
