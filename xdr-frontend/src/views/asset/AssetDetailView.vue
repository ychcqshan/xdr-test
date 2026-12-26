<template>
  <div class="page-main">
    <!-- Elite Header Section -->
    <div class="bento-card page-header-elite mb-10">
      <div class="header-main-alt">
        <div class="asset-info-wrapper">
          <div class="elite-avatar-glow">
            <el-icon size="28" color="white"><Platform /></el-icon>
          </div>
          <div class="titles-elite">
            <div class="title-row">
              <h2>{{ asset?.hostname || '未知设备' }}</h2>
              <div class="status-indicator-pills">
                <span class="status-dot-blink" :class="{ online: asset?.status === 'ONLINE' }"></span>
                <span class="status-text">{{ asset?.status === 'ONLINE' ? '实时在线' : '离线中' }}</span>
              </div>
            </div>
            <div class="sub-badges-elite">
              <span class="info-tag">{{ asset?.ipAddress }}</span>
              <span class="divider-dot"></span>
              <span class="info-tag secondary">{{ asset?.osType || '未知操作系统' }}</span>
              <span class="divider-dot"></span>
              <span class="info-tag secondary">Agent 标识: {{ asset?.agentId?.substring(0, 8) }}...</span>
            </div>
          </div>
        </div>
        <div class="header-actions">
          <!-- Multi-Mode Switcher -->
          <div class="mode-switcher-elite mr-4">
            <div 
              class="mode-pill" 
              :class="{ active: !isTimeMachineActive }"
              @click="resetToRealtime"
            >
              <el-icon><Monitor /></el-icon>
              <span>实时状态</span>
            </div>
            <div 
              class="mode-pill warning" 
              :class="{ active: isTimeMachineActive }"
              @click="toggleTimeMachine"
            >
              <el-icon><Calendar /></el-icon>
              <span>时光机</span>
              <div v-if="isTimeMachineActive" class="pulse-warning"></div>
            </div>
          </div>

          <transition name="fade">
            <div v-if="isTimeMachineActive" class="time-picker-popover">
              <el-date-picker
                v-model="selectedTime"
                type="datetime"
                placeholder="选择回溯时间"
                format="YYYY-MM-DD HH:mm:ss"
                value-format="YYYY-MM-DDTHH:mm:ss"
                @change="fetchHistoryData"
                class="elite-date-picker-mini"
              />
            </div>
          </transition>

          <el-divider direction="vertical" />

          <el-button @click="$router.back()" class="elite-button secondary px-4">
            <el-icon><ArrowLeft /></el-icon>
          </el-button>
          
          <el-button type="primary" class="elite-button shadow-btn" @click="fetchData" :loading="loading">
            <el-icon class="mr-1"><Refresh /></el-icon>
            同步
          </el-button>
        </div>
      </div>
      
      <!-- Time Machine Banner -->
      <transition name="slide-down">
        <div v-if="isTimeMachineActive && selectedTime" class="history-banner">
          <el-icon class="mr-2"><InfoFilled /></el-icon>
          当前正在查看 <strong>{{ formatDateTime(selectedTime) }}</strong> 的历史快照。部分实时监控指标已停用。
        </div>
      </transition>
    </div>

    <!-- 资产画像：一屏看清"这是什么机器、谁在用、风险如何" -->
    <div class="bento-card profile-card mb-10">
      <div class="profile-risk">
        <el-progress
          type="dashboard"
          :percentage="healthScore"
          :width="108"
          :stroke-width="9"
          :color="healthColor"
        >
          <template #default>
            <div class="risk-num" :style="{ color: healthColor }">{{ healthScore }}</div>
            <div class="risk-cap">健康分</div>
          </template>
        </el-progress>
        <div class="risk-level" :style="{ color: healthColor }">{{ healthLabel }}</div>
      </div>

      <div class="profile-divider"></div>

      <div class="profile-metrics">
        <div class="metric">
          <span class="metric-value">{{ details?.processes?.length ?? 0 }}</span>
          <span class="metric-label">运行进程</span>
        </div>
        <div class="metric">
          <span class="metric-value">{{ details?.ports?.length ?? 0 }}</span>
          <span class="metric-label">监听端口</span>
        </div>
        <div class="metric">
          <span class="metric-value">{{ details?.softwares?.length ?? 0 }}</span>
          <span class="metric-label">安装软件</span>
        </div>
        <div class="metric">
          <span class="metric-value">{{ details?.usbDevices?.length ?? 0 }}</span>
          <span class="metric-label">USB 设备</span>
        </div>
        <div class="metric" :class="{ warn: (details?.baselineDeviations ?? 0) > 0 }">
          <span class="metric-value">{{ details?.baselineDeviations ?? 0 }}</span>
          <span class="metric-label">基线偏差</span>
        </div>
        <div class="metric" :class="{ danger: (details?.activeAlerts ?? 0) > 0 }">
          <span class="metric-value">{{ details?.activeAlerts ?? 0 }}</span>
          <span class="metric-label">活跃告警</span>
        </div>
      </div>

      <div class="profile-divider"></div>

      <div class="profile-identity">
        <div class="id-row"><span>资产指纹</span><em :title="asset?.agentId">{{ shortId(asset?.agentId) }}</em></div>
        <div class="id-row"><span>物理地址</span><em>{{ asset?.macAddress || '--' }}</em></div>
        <div class="id-row">
          <span>使用人</span>
          <em>{{ details?.assetUser?.realName || details?.assetUser?.username || asset?.responsiblePerson || '未登记' }}</em>
        </div>
        <div class="id-row"><span>最近心跳</span><em>{{ formatDateTime(asset?.lastHeartbeat) || '--' }}</em></div>
      </div>
    </div>

    <!-- Layout Grid -->
    <el-row :gutter="24">
      <!-- Left Column: Tabs Content -->
      <el-col :span="18">
        <div class="bento-card tab-content-panel">
          <el-tabs v-model="activeTab" class="elite-tabs">
            <el-tab-pane label="性能与配置" name="overview">
              <div class="tab-padding">
                <el-row :gutter="20">
                  <el-col :span="12">
                    <div class="info-section-elite">
                      <h4 class="section-title">硬件参数</h4>
                      <el-descriptions :column="1" class="elite-desc">
                        <el-descriptions-item label="核心型号">{{ details?.baseInfo?.cpuModel || 'Intel(R) Core(TM) i7-10700K' }}</el-descriptions-item>
                        <el-descriptions-item label="物理内存">{{ formatBytes(details?.baseInfo?.memoryTotal) }}</el-descriptions-item>
                        <el-descriptions-item label="内核发行版">{{ details?.baseInfo?.osVersion || '暂无数据' }}</el-descriptions-item>
                        <el-descriptions-item label="架构类型">x86_64 / x64</el-descriptions-item>
                      </el-descriptions>
                    </div>
                  </el-col>
                  <el-col :span="12">
                    <div class="info-section-elite">
                      <h4 class="section-title">
                        权属与归属
                        <!-- 终端登记：Linux 服务器多在装机时命令行填写，
                             但批量部署时常常跳过，事后必须能在页面上补。
                             没有这个入口，"未登记"的终端在非管理员列表里是看不见的。 -->
                        <el-button
                          class="edit-owner-btn"
                          type="primary"
                          link
                          size="small"
                          @click="openOwnerDialog"
                        >
                          <el-icon><Edit /></el-icon>
                          编辑登记
                        </el-button>
                      </h4>
                      <el-descriptions :column="1" class="elite-desc">
                        <el-descriptions-item label="负责人">{{ realUsername(details?.assetUser) }}</el-descriptions-item>
                        <el-descriptions-item label="所属单位">{{ details?.assetUser?.unitLevel1 || '未分配' }}</el-descriptions-item>
                        <el-descriptions-item label="二级单位" v-if="details?.assetUser?.unitLevel2">{{ details?.assetUser?.unitLevel2 }}</el-descriptions-item>
                        <el-descriptions-item label="三级单位" v-if="details?.assetUser?.unitLevel3">{{ details?.assetUser?.unitLevel3 }}</el-descriptions-item>
                        <el-descriptions-item label="四级单位" v-if="details?.assetUser?.unitLevel4">{{ details?.assetUser?.unitLevel4 }}</el-descriptions-item>
                        <el-descriptions-item label="所属组织">{{ details?.assetUser?.department || '未分配' }}</el-descriptions-item>
                        <el-descriptions-item label="岗位">{{ details?.assetUser?.post || '-' }}</el-descriptions-item>
                        <el-descriptions-item label="联系方式">{{ details?.assetUser?.phone || '-' }}</el-descriptions-item>
                        <el-descriptions-item label="邮箱">{{ details?.assetUser?.email || '-' }}</el-descriptions-item>
                      </el-descriptions>
                    </div>
                  </el-col>
                </el-row>
              </div>
            </el-tab-pane>

            <el-tab-pane label="实时进程" name="processes">
              <div class="table-container-elite">
                <div class="tab-search-bar">
                  <el-input
                    v-model="keyword.processes"
                    placeholder="搜索 PID / 进程名 / 用户 / 路径"
                    clearable
                    size="small"
                    class="tab-search-input"
                    @input="onKeywordChange('processes')"
                  >
                    <template #prefix><el-icon><Search /></el-icon></template>
                  </el-input>
                  <span class="tsb-hint">共 {{ filteredTotals.processes }} 条</span>
                </div>
                <el-table :data="paginatedProcesses" class="elite-table no-border-table">
                  <el-table-column prop="pid" label="PID" width="100" />
                  <el-table-column prop="name" label="进程名" width="200">
                    <template #default="{ row }">
                      <span class="text-primary-bold">{{ row.name }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="username" label="用户" width="120" />
                  <el-table-column prop="path" label="路径" show-overflow-tooltip>
                    <template #default="{ row }">
                      <span class="text-muted-sm">{{ row.path || '-' }}</span>
                    </template>
                  </el-table-column>
                  <!--
                    命令行：Linux 无 4688 审计，这是唯一能看到"拿什么参数在跑"的地方。
                    Windows 侧同名列叫 commandLine，这里两个都认，避免两套探针写不同键名
                    导致这一列在某一端永远空白。
                  -->
                  <el-table-column label="命令行" min-width="260" show-overflow-tooltip>
                    <template #default="{ row }">
                      <span class="cmd-cell" :title="row.cmdline || row.commandLine || '-'">
                        {{ row.cmdline || row.commandLine || '-' }}
                      </span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="cpuPercent" label="CPU(%)" width="100">
                    <template #default="{ row }">
                      {{ typeof row.cpuPercent === 'number' ? row.cpuPercent.toFixed(1) : '0.0' }}%
                    </template>
                  </el-table-column>
                  <el-table-column prop="createTime" label="启动于" width="180">
                    <template #default="{ row }">
                      {{ row.createTime ? new Date(row.createTime).toLocaleString() : '-' }}
                    </template>
                  </el-table-column>
                </el-table>
                <div class="pagination-sub">
                  <el-pagination
                    v-model:current-page="processPage"
                    v-model:page-size="pageSize"
                    :total="filteredTotals.processes"
                    layout="total, prev, pager, next"
                    class="elite-pagination sm"
                  />
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="网络连接" name="network">
              <div class="table-container-elite">
                <div class="tab-search-bar">
                  <el-input
                    v-model="keyword.network"
                    placeholder="搜索本地/对端地址、协议、状态、PID"
                    clearable
                    size="small"
                    class="tab-search-input"
                    @input="onKeywordChange('network')"
                  >
                    <template #prefix><el-icon><Search /></el-icon></template>
                  </el-input>
                  <span class="tsb-hint">共 {{ filteredTotals.network }} 条</span>
                </div>
                <el-table :data="paginatedNetwork" class="elite-table no-border-table">
                  <el-table-column prop="localAddr" label="本地地址" width="180" />
                  <el-table-column prop="remoteAddr" label="对端地址" width="180" />
                  <el-table-column prop="protocol" label="协议" width="100" />
                  <el-table-column prop="status" label="状态" width="150" />
                  <el-table-column prop="pid" label="相关进程 (PID)" />
                </el-table>
                <div class="pagination-sub">
                  <el-pagination
                    v-model:current-page="networkPage"
                    v-model:page-size="pageSize"
                    :total="filteredTotals.network"
                    layout="total, prev, pager, next"
                    class="elite-pagination sm"
                  />
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="软件资产" name="software">
              <div class="table-container-elite">
                <div class="tab-search-bar">
                  <el-input
                    v-model="keyword.software"
                    placeholder="搜索软件名称 / 版本 / 发布者"
                    clearable
                    size="small"
                    class="tab-search-input"
                    @input="onKeywordChange('software')"
                  >
                    <template #prefix><el-icon><Search /></el-icon></template>
                  </el-input>
                  <span class="tsb-hint">共 {{ filteredTotals.software }} 条</span>
                </div>
                <el-table :data="paginatedSoftware" class="elite-table no-border-table">
                  <el-table-column prop="name" label="软件名称" />
                  <el-table-column prop="version" label="版本" width="180" />
                  <el-table-column prop="installDate" label="安装时间" width="200" />
                  <el-table-column prop="publisher" label="发布者" />
                </el-table>
                <div class="pagination-sub">
                  <el-pagination
                    v-model:current-page="softwarePage"
                    v-model:page-size="pageSize"
                    :total="filteredTotals.software"
                    layout="total, prev, pager, next"
                    class="elite-pagination sm"
                  />
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="外设记录" name="usb">
              <div class="table-container-elite">
                <div class="tab-header-actions mb-4 flex justify-between items-center">
                  <span class="text-muted-sm">
                    外设接入审计（按设备归并：一行一台设备，插拔次数见「使用次数」）
                  </span>
                  <el-date-picker
                    v-model="auditTimeRange"
                    type="datetimerange"
                    start-placeholder="起始时间"
                    end-placeholder="结束时间"
                    size="small"
                    class="elite-date-range-picker"
                    @change="fetchData"
                    :disabled="isTimeMachineActive"
                  />
                </div>
                <div class="tab-search-bar">
                  <el-input
                    v-model="keyword.usb"
                    placeholder="搜索设备名称 / 硬件 ID / 状态"
                    clearable
                    size="small"
                    class="tab-search-input"
                    @input="onKeywordChange('usb')"
                  >
                    <template #prefix><el-icon><Search /></el-icon></template>
                  </el-input>
                  <span class="tsb-hint">共 {{ filteredTotals.usb }} 台设备</span>
                </div>
                <el-table :data="paginatedUsb" class="elite-table no-border-table">
                  <el-table-column prop="name" label="设备名称" min-width="200" show-overflow-tooltip />
                  <el-table-column label="首次插入" width="180">
                    <template #default="{ row }">
                      {{ formatDateTime(row.firstSeen || row.lastSeen) }}
                    </template>
                  </el-table-column>
                  <el-table-column label="最后插入" width="180">
                    <template #default="{ row }">
                      {{ formatDateTime(row.lastSeen) }}
                    </template>
                  </el-table-column>
                  <el-table-column label="使用次数" width="110" align="center">
                    <template #default="{ row }">
                      <span class="usb-insert-count">{{ row.insertCount || 1 }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="status" label="当前状态" width="120">
                    <template #default="{ row }">
                      <el-tag :type="row.status === 'CONNECTED' ? 'success' : 'info'" size="small">
                        {{ row.status === 'CONNECTED' ? '已连接' : '历史记录' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column label="操作" width="100" fixed="right">
                    <template #default="{ row }">
                      <el-button link type="primary" size="small" @click="showUsbDetail(row)">
                        详情
                      </el-button>
                    </template>
                  </el-table-column>
                </el-table>
                <div class="pagination-sub">
                  <el-pagination
                    v-model:current-page="usbPage"
                    v-model:page-size="pageSize"
                    :total="filteredTotals.usb"
                    layout="total, prev, pager, next"
                    class="elite-pagination sm"
                  />
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="登录审计" name="logins">
              <div class="table-container-elite">
                <div class="tab-header-actions mb-4 flex justify-between items-center">
                  <span class="text-muted-sm">系统登录审计日志 (历史全量回溯)</span>
                  <el-date-picker
                    v-model="auditTimeRange"
                    type="datetimerange"
                    start-placeholder="起始时间"
                    end-placeholder="结束时间"
                    size="small"
                    class="elite-date-range-picker"
                    @change="fetchData"
                    :disabled="isTimeMachineActive"
                  />
                </div>
                <div class="tab-search-bar">
                  <el-input
                    v-model="keyword.logins"
                    placeholder="搜索登录账户 / 源 IP / 会话方式"
                    clearable
                    size="small"
                    class="tab-search-input"
                    @input="onKeywordChange('logins')"
                  >
                    <template #prefix><el-icon><Search /></el-icon></template>
                  </el-input>
                  <span class="tsb-hint">共 {{ filteredTotals.logins }} 条</span>
                </div>
                <el-table :data="paginatedLogins" class="elite-table no-border-table">
                  <el-table-column prop="userName" label="登录账户" width="180">
                    <template #default="{ row }">
                      <div class="user-cell">
                        <el-icon class="mr-2"><UserFilled /></el-icon>
                        <span class="text-primary-bold">{{ row.userName }}</span>
                      </div>
                    </template>
                  </el-table-column>
                  <el-table-column prop="host" label="源 IP / 地址" width="180" />
                  <el-table-column prop="loginTime" label="登录时间" width="200">
                    <template #default="{ row }">
                      {{ row.loginTime ? formatDateTime(row.loginTime) : '-' }}
                    </template>
                  </el-table-column>
                  <el-table-column prop="status" label="类型" width="120">
                    <template #default="{ row }">
                      <el-tag :type="row.status === 'ACTIVE' ? 'success' : 'warning'" size="small" effect="dark">
                        {{ row.status === 'ACTIVE' ? '当前在线' : '历史登录' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="terminal" label="会话方式">
                    <template #default="{ row }">
                      <span class="text-muted-sm">{{ row.terminal || '系统默认' }}</span>
                    </template>
                  </el-table-column>
                </el-table>
                <div class="pagination-sub">
                  <el-pagination
                    v-model:current-page="loginPage"
                    v-model:page-size="pageSize"
                    :total="filteredTotals.logins"
                    layout="total, prev, pager, next"
                    class="elite-pagination sm"
                  />
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="网络流量" name="traffic">
              <div class="table-container-elite">
                <div class="tab-header-actions mb-4 flex justify-between items-center">
                  <div class="audit-title">
                    <span class="at-main">流量会话审计</span>
                    <span class="at-sub">按连接时间回溯 · 展示最近采集的会话样本</span>
                  </div>
                  <el-date-picker
                    v-model="auditTimeRange"
                    type="datetimerange"
                    start-placeholder="起始时间"
                    end-placeholder="结束时间"
                    size="small"
                    class="elite-date-range-picker"
                    @change="fetchData"
                    :disabled="isTimeMachineActive"
                  />
                </div>

                <div class="tab-search-bar">
                  <el-input
                    v-model="keyword.traffic"
                    placeholder="搜索源/目的 IP、端口、协议"
                    clearable
                    size="small"
                    class="tab-search-input"
                    @input="onKeywordChange('traffic')"
                  >
                    <template #prefix><el-icon><Search /></el-icon></template>
                  </el-input>
                  <span class="tsb-hint">筛选后 {{ filteredTotals.traffic }} 条</span>
                </div>

                <div v-if="trafficRows.length" class="audit-strip">
                  <div class="as-i">
                    <span>会话样本</span>
                    <b>{{ trafficRows.length }}</b>
                  </div>
                  <div class="as-i">
                    <span>独立目标</span>
                    <b>{{ trafficStats.targets }}</b>
                  </div>
                  <div class="as-i">
                    <span>连接总数</span>
                    <b>{{ trafficStats.total }}</b>
                  </div>
                  <div class="as-i wide">
                    <span>主要协议</span>
                    <b class="proto">
                      <em v-for="p in trafficStats.protos" :key="p.name">{{ p.name }} {{ p.pct }}%</em>
                    </b>
                  </div>
                  <div class="as-i">
                    <span>最近采集</span>
                    <b class="mono">{{ trafficStats.latest || '—' }}</b>
                  </div>
                </div>

                <el-table :data="paginatedTraffic" class="elite-table no-border-table" v-if="trafficRows.length">
                  <el-table-column prop="timestamp" label="采集时间" width="190">
                    <template #default="{ row }">
                      <span class="mono">{{ row.timestamp ? formatDateTime(row.timestamp) : '-' }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column label="源" min-width="170">
                    <template #default="{ row }">
                      <span class="mono">{{ row.srcIp }}<span class="port" v-if="row.srcPort">:{{ row.srcPort }}</span></span>
                    </template>
                  </el-table-column>
                  <el-table-column label="目的" min-width="240">
                    <template #default="{ row }">
                      <span class="mono">{{ row.dstIp }}<span class="port">:{{ row.dstPort }}</span></span>
                      <span class="svc-tag" v-if="portService(row.dstPort)">{{ portService(row.dstPort) }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="protocol" label="协议" width="110">
                    <template #default="{ row }">
                      <el-tag size="small" :type="getProtocolType(row.protocol)" effect="light">
                        {{ formatProtocol(row.protocol) }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="sessions" label="会话数" width="110" sortable>
                    <template #default="{ row }">
                      <span class="sess-cell">{{ row.sessions ?? '—' }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="count" label="报文计数" width="130" sortable>
                    <template #default="{ row }">
                      <span class="count-cell">{{ row.count }}</span>
                    </template>
                  </el-table-column>
                </el-table>

                <!-- 空态：说清为什么没数据，而不是干瘪的"暂无" -->
                <div v-else class="audit-empty">
                  <el-icon class="ae-icon"><DataLine /></el-icon>
                  <div class="ae-title">该时间范围没有流量会话</div>
                  <ul class="ae-list">
                    <li>流量审计依赖网卡混杂模式抓包：终端需安装 <b>Npcap</b> 且探针以管理员/SYSTEM 运行。</li>
                    <li>Win7 产线不打包抓包依赖，只上报进程、端口、软件等资产项。</li>
                    <li>若刚重装探针，首个采集周期（默认 60 秒）结束后才会有数据。</li>
                  </ul>
                </div>

                <div class="pagination-sub" v-if="trafficRows.length">
                  <el-pagination
                    v-model:current-page="trafficPage"
                    v-model:page-size="pageSize"
                    :total="filteredTotals.traffic"
                    layout="total, prev, pager, next"
                    class="elite-pagination sm"
                  />
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="DNS 解析审计" name="dns">
              <div class="table-container-elite">
                <div class="tab-header-actions mb-4 flex justify-between items-center">
                  <div class="audit-title">
                    <span class="at-main">DNS 解析审计</span>
                    <span class="at-sub">
                      终端外联域名追踪 · 支持时间漫游
                      <span v-if="!isTimeMachineActive" class="live-hint">每 3 秒自动刷新</span>
                    </span>
                  </div>
                  <el-date-picker
                    v-model="auditTimeRange"
                    type="datetimerange"
                    start-placeholder="起始时间"
                    end-placeholder="结束时间"
                    size="small"
                    class="elite-date-range-picker"
                    @change="fetchData"
                    :disabled="isTimeMachineActive"
                  />
                </div>

                <div class="tab-search-bar">
                  <el-input
                    v-model="keyword.dns"
                    placeholder="搜索域名"
                    clearable
                    size="small"
                    class="tab-search-input"
                    @input="onKeywordChange('dns')"
                  >
                    <template #prefix><el-icon><Search /></el-icon></template>
                  </el-input>
                  <span class="tsb-hint">筛选后 {{ filteredTotals.dns }} 条</span>
                </div>

                <div class="dns-layout" v-if="dnsRows.length">
                  <div class="dns-main">
                    <div class="dns-timeline-container">
                      <el-timeline>
                        <el-timeline-item
                          v-for="(row, idx) in paginatedDns"
                          :key="idx"
                          :timestamp="row.timestamp ? formatDateTime(row.timestamp) : '-'"
                          placement="top"
                          :type="idx === 0 ? 'primary' : 'info'"
                          :hollow="idx !== 0"
                        >
                          <el-card shadow="hover" class="dns-timeline-card">
                            <div class="dns-query-item">
                              <el-icon class="dq-icon"><Connection /></el-icon>
                              <span class="dq-name">{{ row.querydnsname }}</span>
                              <span class="dq-flag" :class="domainFlag(row.querydnsname).tone">
                                {{ domainFlag(row.querydnsname).label }}
                              </span>
                            </div>
                          </el-card>
                        </el-timeline-item>
                      </el-timeline>
                    </div>
                    <div class="pagination-sub">
                      <el-pagination
                        v-model:current-page="dnsPage"
                        v-model:page-size="pageSize"
                        :total="filteredTotals.dns"
                        layout="total, prev, pager, next"
                        class="elite-pagination sm"
                      />
                    </div>
                  </div>

                  <aside class="dns-side">
                    <div class="ds-title">
                      高频域名
                      <span>按解析次数</span>
                    </div>
                    <div v-for="d in topDomains" :key="d.name" class="ds-row">
                      <span class="ds-name" :title="d.name">{{ d.name }}</span>
                      <span class="ds-bar"><i :style="{ width: d.pct + '%' }"></i></span>
                      <b>{{ d.count }}</b>
                    </div>
                    <div class="ds-foot">
                      共 {{ dnsStats.unique }} 个域名 · 最近 {{ dnsStats.latest || '—' }}
                    </div>
                  </aside>
                </div>

                <div v-else class="audit-empty">
                  <el-icon class="ae-icon"><Connection /></el-icon>
                  <div class="ae-title">该时间范围没有 DNS 解析记录</div>
                  <ul class="ae-list">
                    <li>DNS 审计来自网卡抓包（UDP/53），需安装 <b>Npcap</b> 且探针具备管理员权限。</li>
                    <li>加密 DNS（DoH/DoT，走 443/853）不属于明文解析，抓不到查询名。</li>
                    <li>可由「入侵排查」里的本地 DNS 缓存快照交叉核对，确认终端确实有外联行为。</li>
                  </ul>
                </div>
              </div>
            </el-tab-pane>

            <el-tab-pane label="入侵排查" name="intrusion">
              <IntrusionReport :agent-id="agentId" />
            </el-tab-pane>
          </el-tabs>
        </div>
      </el-col>

      <!-- Right Column: Sidebar Stats -->
      <el-col :span="6">
        <div class="bento-card sidebar-stat-card mb-4">
          <h4 class="sidebar-title">探针状态</h4>
          <div class="probe-state">
            <span class="ps-dot" :class="asset?.status === 'ONLINE' ? 'on' : 'off'"></span>
            <b>{{ asset?.status === 'ONLINE' ? '在线' : '离线' }}</b>
            <span class="ps-ver">v{{ asset?.agentVersion || '—' }}</span>
          </div>
          <div class="ps-rows">
            <div class="ps-row">
              <span>最近心跳</span>
              <b>{{ agoText(asset?.lastHeartbeat) }}</b>
            </div>
            <div class="ps-row">
              <span>最近流量样例</span>
              <b :class="{ mute: !trafficStats.latest }">{{ trafficStats.latest || '无' }}</b>
            </div>
            <div class="ps-row">
              <span>最近 DNS 解析</span>
              <b :class="{ mute: !dnsStats.latest }">{{ dnsStats.latest || '无' }}</b>
            </div>
          </div>
          <p class="ps-tip">
            流量与 DNS 依赖网卡抓包（Npcap + 管理员权限）；取不到时不代表终端没有外联。
          </p>
        </div>
        
        <div class="bento-card sidebar-stat-card">
          <h4 class="sidebar-title">安全评分</h4>
          <div class="score-circle-wrapper">
            <div class="score-circle" :style="{ borderColor: getRiskColor(asset?.riskScore) }">
              <span class="score-num" :style="{ color: getRiskColor(asset?.riskScore) }">
                {{ asset?.riskScore ?? 100 }}
              </span>
              <span class="score-unit">{{ getScoreLevel(asset?.riskScore) }}</span>
            </div>
          </div>
          <ul class="score-risk-list">
            <li>
              <span class="bullet" :class="details?.baselineDeviations > 0 ? 'warn' : 'secure'"></span>
              基线偏差: {{ details?.baselineDeviations ?? 0 }}
            </li>
            <li>
              <span class="bullet" :class="details?.activeAlerts > 0 ? 'danger' : 'secure'"></span>
              未处理告警: {{ details?.activeAlerts ?? 0 }}
            </li>
          </ul>
        </div>
      </el-col>
    </el-row>

    <!-- 外设详情抽屉：表格只保留"设备名称/首次插入/最后插入/使用次数/状态"，
         硬件 ID、盘符等排查才用到的字段收进这里，避免主表被长字符串挤爆。 -->
    <el-drawer v-model="usbDrawerVisible" title="外设接入详情" size="440px">
      <div v-if="usbDetailRow" class="usb-detail-panel">
        <div class="udp-row">
          <span class="udp-k">设备名称</span>
          <span class="udp-v">{{ usbDetailRow.name || '—' }}</span>
        </div>
        <div class="udp-row">
          <span class="udp-k">设备类型</span>
          <span class="udp-v">{{ usbClassText(usbDetailRow.class) }}</span>
        </div>
        <div class="udp-row">
          <span class="udp-k">当前状态</span>
          <span class="udp-v">
            <el-tag :type="usbDetailRow.status === 'CONNECTED' ? 'success' : 'info'" size="small">
              {{ usbDetailRow.status === 'CONNECTED' ? '已连接' : '历史记录' }}
            </el-tag>
          </span>
        </div>
        <div class="udp-row">
          <span class="udp-k">首次插入</span>
          <span class="udp-v">{{ formatDateTime(usbDetailRow.firstSeen || usbDetailRow.lastSeen) }}</span>
        </div>
        <div class="udp-row">
          <span class="udp-k">最后插入</span>
          <span class="udp-v">{{ formatDateTime(usbDetailRow.lastSeen) }}</span>
        </div>
        <div class="udp-row">
          <span class="udp-k">使用次数</span>
          <span class="udp-v">{{ usbDetailRow.insertCount || 1 }} 次</span>
        </div>
        <div class="udp-row udp-block">
          <span class="udp-k">硬件 ID</span>
          <code class="udp-code">{{ usbDetailRow.deviceId || '—' }}</code>
        </div>
        <div v-if="usbDetailRow.driveLetters?.length" class="udp-row">
          <span class="udp-k">当前盘符</span>
          <span class="udp-v">{{ usbDetailRow.driveLetters.join(' / ') }}</span>
        </div>
        <div class="udp-row udp-block">
          <span class="udp-k">原始快照</span>
          <pre class="udp-code">{{ JSON.stringify(usbDetailRow, null, 2) }}</pre>
        </div>
      </div>
    </el-drawer>

    <!-- 终端登记编辑：覆盖 Linux 安装时未填 / 填错的情况 -->
    <el-dialog v-model="ownerDialogVisible" title="终端登记信息" width="560px" class="owner-dialog">
      <p class="owner-hint">
        单位与责任人决定该终端在各页面的可见范围（非管理员按单位过滤），请填写准确。
        装机时若已用 <code>--unit1=</code> 等参数填写过，此处显示的就是当时的取值。
      </p>
      <el-form :model="ownerForm" label-width="90px" class="owner-form">
        <el-form-item label="一级单位">
          <el-input v-model="ownerForm.unitLevel1" placeholder="例如：某某市公安局" clearable />
        </el-form-item>
        <el-form-item label="二级单位">
          <el-input v-model="ownerForm.unitLevel2" placeholder="例如：网络安全保卫支队" clearable />
        </el-form-item>
        <el-form-item label="三级单位">
          <el-input v-model="ownerForm.unitLevel3" placeholder="选填" clearable />
        </el-form-item>
        <el-form-item label="四级单位">
          <el-input v-model="ownerForm.unitLevel4" placeholder="选填" clearable />
        </el-form-item>
        <el-form-item label="部门">
          <el-input v-model="ownerForm.department" placeholder="选填" clearable />
        </el-form-item>
        <el-form-item label="使用人">
          <el-input v-model="ownerForm.username" placeholder="姓名或工号" clearable />
        </el-form-item>
        <el-form-item label="岗位">
          <el-input v-model="ownerForm.post" placeholder="选填" clearable />
        </el-form-item>
        <el-form-item label="联系电话">
          <el-input v-model="ownerForm.phone" placeholder="选填" clearable />
        </el-form-item>
        <el-form-item label="邮箱">
          <el-input v-model="ownerForm.email" placeholder="选填" clearable />
        </el-form-item>
      </el-form>
      <template #footer>
        <el-button @click="ownerDialogVisible = false">取消</el-button>
        <el-button type="primary" :loading="ownerSaving" @click="submitOwner">保存</el-button>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, onMounted, computed, watch, onUnmounted } from 'vue'
import { useRoute } from 'vue-router'
import { getAssetDetail, getAssetDetails, getAssetTimeline, getAssetEvents, saveAssetUser } from '@/api/asset'
import { notify } from '@/components/feedback/toastStore'
import { 
  Platform, Refresh, ArrowLeft, UserFilled,
  InfoFilled, Calendar, Connection, Monitor,
  Search, DataLine, Edit
} from '@element-plus/icons-vue'
import dayjs from 'dayjs'
import IntrusionReport from './components/IntrusionReport.vue'

const route = useRoute()
const assetId = route.params.id as string
const agentId = route.query.agentId as string

const asset = ref<any>(null)
const details = ref<any>(null)
const activeTab = ref('overview')
const pageSize = ref(12)
const loading = ref(false)

// Time Machine State
const isTimeMachineActive = ref(false)
const selectedTime = ref('')

const processPage = ref(1)
const networkPage = ref(1)
const softwarePage = ref(1)
const usbPage = ref(1)
const loginPage = ref(1)
const trafficPage = ref(1)
const dnsPage = ref(1)
const auditTimeRange = ref<any>([])

/** 流量 / DNS 原始行：优先详情接口，时间漫游时由快照数据填充 */
const trafficRows = computed<any[]>(() => details.value?.traffic || [])
const dnsRows = computed<any[]>(() => details.value?.dnsQueries || [])

/* ---------------- 七表统一查询 ----------------
 * 为什么在前端过滤而不是加后端接口：
 *   详情接口一次已把数据（USB 归并后几十行、进程/软件千级、流量最多 2000 行）
 *   全量下发，再翻页只需在本地切片。加后端查询接口等于把同一份数据再取一遍，
 *   还引入"筛选后分页该由谁算"的一致性问题。
 *   真正需要服务端发力的是时间范围（已由 auditTimeRange → fetchData 承担）。
 */

/** 各表关键词。分表存储，切标签互不影响，也不会因切页丢失。 */
const keyword = ref<Record<string, string>>({
  processes: '', network: '', software: '', usb: '',
  logins: '', traffic: '', dns: ''
})

function onKeywordChange(tab: string) {
  // 搜索条件一变就回第一页，否则停在第 8 页看到空表会以为没数据
  const pageMap: Record<string, any> = {
    processes: processPage, network: networkPage, software: softwarePage,
    usb: usbPage, logins: loginPage, traffic: trafficPage, dns: dnsPage
  }
  if (pageMap[tab]) pageMap[tab].value = 1
}

/** 大小写不敏感的多字段包含匹配。值缺失当作空串，不会因 null 抛错。 */
function matchRow(row: any, fields: string[], kw: string) {
  if (!kw) return true
  const q = kw.trim().toLowerCase()
  if (!q) return true
  return fields.some((f) => String(row?.[f] ?? '').toLowerCase().includes(q))
}

/** 过滤 + 分页的通用实现：先筛后排页，total 用筛选后的长度 */
function pageOf(rows: any[], pageRef: any, kw: string, fields: string[]) {
  const filtered = kw.trim() ? rows.filter((r) => matchRow(r, fields, kw)) : rows
  const start = (pageRef.value - 1) * pageSize.value
  return { rows: filtered.slice(start, start + pageSize.value), total: filtered.length }
}

/** 各表的可搜索字段（对运维排查最常用的那几列） */
const SEARCH_FIELDS: Record<string, string[]> = {
  processes: ['pid', 'name', 'username', 'path', 'cmdline'],
  network: ['localAddr', 'remoteAddr', 'protocol', 'status', 'pid'],
  software: ['name', 'version', 'publisher', 'installDate'],
  usb: ['name', 'deviceId', 'status'],
  logins: ['userName', 'terminal', 'loginTime', 'sourceIp', 'status'],
  traffic: ['srcIp', 'srcPort', 'dstIp', 'dstPort', 'protocol'],
  dns: ['querydnsname']
}

/**
 * 索引取值兜底。
 *
 * 两个 Record 都是按 tab 名索引的，而"某个 tab 名不在表里"在运行时是可能的
 * （新增标签忘了登记 SEARCH_FIELDS 就会拿到 undefined）。
 * tsconfig 从 @vue/tsconfig 继承了 noUncheckedIndexedAccess，索引访问本来就是
 * `T | undefined`——这里显式兜底，而不是在每个调用点加 `!`：
 * 真拿到 undefined 时应该表现为"不筛任何字段"，而不是让整个页面白屏。
 */
function searchFieldsOf(tab: string): string[] {
  return SEARCH_FIELDS[tab] ?? []
}

function keywordOf(tab: string): string {
  return keyword.value[tab] ?? ''
}

/** 当前标签页的筛选结果（供分页组件显示 total） */
const filteredTotals = computed<Record<string, number>>(() => {
  const g = (tab: string, rows: any[]) => {
    const kw = keywordOf(tab)
    return kw.trim()
      ? rows.filter((r) => matchRow(r, searchFieldsOf(tab), kw)).length
      : rows.length
  }
  return {
    processes: g('processes', details.value?.processes || []),
    network: g('network', details.value?.ports || []),
    software: g('software', details.value?.softwares || []),
    usb: g('usb', details.value?.usbDevices || []),
    logins: g('logins', details.value?.logins || []),
    traffic: g('traffic', trafficRows.value),
    dns: g('dns', dnsRows.value)
  }
})

const paginatedDns = computed(() => {
  const { rows } = pageOf(dnsRows.value, dnsPage, keywordOf('dns'), searchFieldsOf('dns'))
  return rows
})

const paginatedProcesses = computed(() => {
  const { rows } = pageOf(
    details.value?.processes || [], processPage, keywordOf('processes'), searchFieldsOf('processes')
  )
  return rows
})

const paginatedNetwork = computed(() => {
  const { rows } = pageOf(
    details.value?.ports || [], networkPage, keywordOf('network'), searchFieldsOf('network')
  )
  return rows
})

const paginatedSoftware = computed(() => {
  const { rows } = pageOf(
    details.value?.softwares || [], softwarePage, keywordOf('software'), searchFieldsOf('software')
  )
  return rows
})

const paginatedUsb = computed(() => {
  const { rows } = pageOf(
    details.value?.usbDevices || [], usbPage, keywordOf('usb'), searchFieldsOf('usb')
  )
  return rows
})

/* 外设详情抽屉 */
const usbDrawerVisible = ref(false)
const usbDetailRow = ref<any>(null)

function showUsbDetail(row: any) {
  usbDetailRow.value = row
  usbDrawerVisible.value = true
}

function usbClassText(cls?: string) {
  if (!cls) return '—'
  const c = String(cls).toUpperCase()
  if (c === 'CDROM') return '外置光驱 / 刻录设备'
  if (c === 'DISKDRIVE') return '移动存储（U 盘 / 移动硬盘）'
  return cls
}

const paginatedLogins = computed(() => {
  const { rows } = pageOf(details.value?.logins || [], loginPage, keywordOf('logins'), searchFieldsOf('logins'))
  return rows
})

const paginatedTraffic = computed(() => {
  const { rows } = pageOf(trafficRows.value, trafficPage, keywordOf('traffic'), searchFieldsOf('traffic'))
  return rows
})

/* ---------------- 流量 / DNS 汇总 ---------------- */

const trafficStats = computed(() => {
  const rows = trafficRows.value
  const targets = new Set<string>()
  const protos = new Map<string, number>()
  let total = 0
  let latest = ''
  rows.forEach((r) => {
    if (r.dstIp) targets.add(String(r.dstIp))
    const p = formatProtocol(r.protocol)
    protos.set(p, (protos.get(p) || 0) + (Number(r.count) || 0))
    total += Number(r.count) || 0
    if (r.timestamp && String(r.timestamp) > latest) latest = String(r.timestamp)
  })
  const protoList = Array.from(protos.entries())
    .sort((a, b) => b[1] - a[1])
    .slice(0, 3)
    .map(([name, cnt]) => ({ name, pct: total ? Math.round((cnt * 100) / total) : 0 }))
  return {
    targets: targets.size,
    total,
    protos: protoList,
    latest: latest ? formatDateTime(latest) : ''
  }
})

const dnsStats = computed(() => {
  const rows = dnsRows.value
  const names = new Set<string>()
  let latest = ''
  rows.forEach((r) => {
    if (r.querydnsname) names.add(String(r.querydnsname))
    if (r.timestamp && String(r.timestamp) > latest) latest = String(r.timestamp)
  })
  return { unique: names.size, latest: latest ? formatDateTime(latest) : '' }
})

const topDomains = computed(() => {
  const map = new Map<string, number>()
  dnsRows.value.forEach((r) => {
    const n = String(r.querydnsname || '').trim()
    if (!n) return
    map.set(n, (map.get(n) || 0) + 1)
  })
  const list = Array.from(map.entries()).sort((a, b) => b[1] - a[1]).slice(0, 8)
  const max = list.length ? list[0]![1] : 0
  return list.map(([name, count]) => ({
    name,
    count,
    pct: max ? Math.max(8, Math.round((count * 100) / max)) : 0
  }))
})

/** 常见端口 → 服务名，避免审计表里只有一串数字 */
const PORT_SERVICE: Record<string, string> = {
  '20': 'FTP-DATA', '21': 'FTP', '22': 'SSH', '23': 'Telnet', '25': 'SMTP',
  '53': 'DNS', '67': 'DHCP', '68': 'DHCP', '80': 'HTTP', '110': 'POP3',
  '123': 'NTP', '135': 'RPC', '137': 'NetBIOS', '139': 'NetBIOS', '143': 'IMAP',
  '161': 'SNMP', '389': 'LDAP', '443': 'HTTPS', '445': 'SMB', '465': 'SMTPS',
  '587': 'SMTP', '636': 'LDAPS', '853': 'DoT', '993': 'IMAPS', '995': 'POP3S',
  '1433': 'MSSQL', '1521': 'Oracle', '3306': 'MySQL', '3389': 'RDP',
  '5432': 'PostgreSQL', '6379': 'Redis', '8080': 'HTTP-Alt', '8443': 'HTTPS-Alt',
  '9200': 'Elasticsearch', '27017': 'MongoDB'
}

function portService(port: any) {
  const key = String(port ?? '')
  return PORT_SERVICE[key] || ''
}

/**
 * 域名粗分类：只做"能不能一眼看出这是谁"的提示，
 * 不做拦截判定（判定必须靠规则/情报，不能靠后缀猜）。
 */
function domainFlag(name: string) {
  const n = String(name || '').toLowerCase()
  if (/\.(top|xyz|cc|tk|pw|buzz|icu|cyou)$/.test(n)) return { label: '可疑后缀', tone: 'warn' }
  if (/(microsoft|windows|office|azure|bing|msn)\./.test(n)) return { label: '微软', tone: 'know' }
  if (/(apple|icloud)\./.test(n)) return { label: 'Apple', tone: 'know' }
  if (/(google|gstatic|googleapis|youtube)\./.test(n)) return { label: 'Google', tone: 'know' }
  if (/(tencent|qq|weixin|wechat|gtimg)\./.test(n)) return { label: '腾讯', tone: 'know' }
  if (/(aliyun|alibaba|alicdn|taobao)\./.test(n)) return { label: '阿里', tone: 'know' }
  if (/(baidu|bdstatic)\./.test(n)) return { label: '百度', tone: 'know' }
  if (/(doubao|volces|byteimg|bytedance|feishu)\./.test(n)) return { label: '字节', tone: 'know' }
  return { label: '未知', tone: 'mute' }
}

/* ---------------- 终端登记 ---------------- */

/**
 * 「未登记」是服务端在 username 空值时写的占位值（该列 NOT NULL），
 * 直接展示会在页面上看到"负责人：未登记"，与"未填写"语义一致但不该混入真实姓名判断。
 */
function realUsername(u: any): string {
  if (!u) return '未登记'
  const name = String(u.username || u.realName || '').trim()
  if (!name || name === '未登记') return '未登记'
  return name
}

const ownerDialogVisible = ref(false)
const ownerSaving = ref(false)
const ownerForm = ref<Record<string, string>>({
  unitLevel1: '', unitLevel2: '', unitLevel3: '', unitLevel4: '',
  department: '', username: '', post: '', phone: '', email: ''
})

function openOwnerDialog() {
  const u = details.value?.assetUser || {}
  // 逐字段兜底成空串：el-input 拿到 undefined 会报警告，且清空行为不一致
  ownerForm.value = {
    unitLevel1: u.unitLevel1 || '',
    unitLevel2: u.unitLevel2 || '',
    unitLevel3: u.unitLevel3 || '',
    unitLevel4: u.unitLevel4 || '',
    department: u.department || '',
    username: realUsername(u) === '未登记' ? '' : (u.username || ''),
    post: u.post || '',
    phone: u.phone || '',
    email: u.email || ''
  }
  ownerDialogVisible.value = true
}

async function submitOwner() {
  if (!agentId) {
    notify.error('缺少终端标识，无法保存')
    return
  }
  ownerSaving.value = true
  try {
    const res: any = await saveAssetUser(agentId, { ...ownerForm.value })
    if (res?.code === 200) {
      notify.success('登记信息已保存')
      ownerDialogVisible.value = false
      // 重新拉详情：归属会影响侧边栏与列表，只改本地态会和服务端不一致
      await fetchData()
    } else {
      notify.error(res?.message || '保存失败')
    }
  } catch {
    // 拦截器已按服务端 message 弹过错误提示，这里不再二次弹窗
    // （原来这里又写了一条"保存失败，请检查权限或网络"，同一次失败会连出两个 toast）
  } finally {
    ownerSaving.value = false
  }
}

onMounted(() => fetchData())

let dnsRefreshTimer: any = null

watch(activeTab, (newTab) => {
  if (newTab === 'dns' && !isTimeMachineActive.value) {
    if (!dnsRefreshTimer) {
      dnsRefreshTimer = setInterval(() => {
        if (isTimeMachineActive.value) return
        // 只取 DNS 单类最近 100 条。
        // 原来是每 3 秒拉一次 /details（六次查询 + 两次远程调用，实测 7.5s），
        // 请求永远叠着上一个没跑完的，页面看着像"一直没数据"。
        getAssetEvents(agentId, 'DNS', 100)
          .then((res: any) => {
            if (!details.value) return
            // 就地替换 DNS 列表，其余字段保持不动，避免整页闪烁
            details.value = { ...details.value, dnsQueries: res.data || [] }
          })
          .catch(() => {})
      }, 3000)
    }
  } else {
    if (dnsRefreshTimer) {
      clearInterval(dnsRefreshTimer)
      dnsRefreshTimer = null
    }
  }
})

onUnmounted(() => {
  if (dnsRefreshTimer) clearInterval(dnsRefreshTimer)
})
async function fetchData() {
  try {
    loading.value = true
    let startTime = ''
    let endTime = ''
    if (auditTimeRange.value && auditTimeRange.value.length === 2) {
      startTime = dayjs(auditTimeRange.value[0]).format('YYYY-MM-DDTHH:mm:ss')
      endTime = dayjs(auditTimeRange.value[1]).format('YYYY-MM-DDTHH:mm:ss')
    }

    const [resAsset, resDetails] = await Promise.all([
      getAssetDetail(assetId),
      getAssetDetails(agentId, startTime, endTime)
    ])
    asset.value = resAsset.data
    // Only update if not in history mode
    if (!isTimeMachineActive.value) {
      details.value = resDetails.data
    }
  } catch { /* ignored */ } finally {
    loading.value = false
  }
}

function toggleTimeMachine() {
  isTimeMachineActive.value = !isTimeMachineActive.value
  if (!isTimeMachineActive.value) {
    resetToRealtime()
  }
}

async function fetchHistoryData() {
  if (!selectedTime.value) return
  loading.value = true
  try {
    const res = await getAssetTimeline(agentId, selectedTime.value)
    // Convert HostAssetRecord list to details format
    const historyRecords = res.data
    if (!historyRecords || historyRecords.length === 0) {
      notify.info('该时间点暂无历史快照数据')
      return
    }
    const newDetails = {
      baseInfo: asset.value,
      assetUser: details.value?.assetUser, // Keep current user info for context
      processes: [],
      ports: [],
      softwares: [],
      usbDevices: [],
      logins: [],
      traffic: [],
      dnsQueries: []
    } as any

    historyRecords.forEach((record: any) => {
      try {
        const itemData = JSON.parse(record.assetData)
        switch (record.assetType) {
          case 'HOST_INFO':
            newDetails.baseInfo = itemData
            break
          case 'PROCESS': newDetails.processes.push(itemData); break
          case 'NETWORK': newDetails.ports.push(itemData); break
          case 'SOFTWARE': newDetails.softwares.push(itemData); break
          case 'USB': newDetails.usbDevices.push(itemData); break
          case 'LOGIN': newDetails.logins.push(itemData); break
          case 'TRAFFIC': newDetails.traffic.push(itemData); break
          case 'DNS': newDetails.dnsQueries.push(itemData); break
        }
      } catch (e) { /* skip */ }
    })
    details.value = newDetails
    // Reset all pagination
    processPage.value = 1
    networkPage.value = 1
    softwarePage.value = 1
    usbPage.value = 1
    loginPage.value = 1
    trafficPage.value = 1
    dnsPage.value = 1
  } catch (e) {
    // 拦截器已提示，这里只记日志（原来还会再弹一条"获取历史快照失败"）
    console.error('Failed to fetch history', e)
  } finally {
    loading.value = false
  }
}

function resetToRealtime() {
  selectedTime.value = ''
  isTimeMachineActive.value = false
  fetchData()
}

function getProtocolType(proto: number) {
  switch (proto) {
    case 6: return 'success'
    case 17: return 'warning'
    case 1: return 'danger'
    default: return 'info'
  }
}

function getScoreLevel(score: number) {
  if (score >= 90) return '优秀'
  if (score >= 80) return '良好'
  if (score >= 60) return '预警'
  return '危险'
}

function getRiskColor(score: number) {
  if (score >= 90) return '#10B981' // Green
  if (score >= 80) return '#3B82F6' // Blue
  if (score >= 60) return '#F59E0B' // Orange
  return '#EF4444' // Red
}

function formatProtocol(proto: number) {
  const map: Record<number, string> = {
    1: 'ICMP',
    2: 'IGMP',
    6: 'TCP',
    17: 'UDP',
    41: 'IPv6',
    47: 'GRE',
    50: 'ESP',
    51: 'AH',
    58: 'ICMPv6',
    89: 'OSPF',
    115: 'L2TP'
  }
  return map[proto] || `PROTO ${proto}`
}

function formatDateTime(val: string) {
  // dayjs(undefined) 会返回"当前时间"，会让缺失心跳的资产显示成刚刚在线
  if (!val) return ''
  return dayjs(val).format('YYYY-MM-DD HH:mm:ss')
}

/** 相对时间：心跳这类"多久以前"比绝对时间更有判断价值 */
function agoText(val: string) {
  if (!val) return '无记录'
  const diff = Date.now() - dayjs(val).valueOf()
  if (Number.isNaN(diff)) return '无记录'
  if (diff < 0) return '刚刚'
  const min = Math.floor(diff / 60000)
  if (min < 1) return '刚刚'
  if (min < 60) return `${min} 分钟前`
  const hour = Math.floor(min / 60)
  if (hour < 24) return `${hour} 小时前`
  const day = Math.floor(hour / 24)
  return `${day} 天前`
}

function formatBytes(bytes: number) {
  if (!bytes) return '-'
  const gb = bytes / (1024 * 1024 * 1024)
  return gb.toFixed(1) + ' GB'
}

/** 健康分：后端 100 减去告警/基线扣分，越高越健康 */
const healthScore = computed(() => {
  const s = asset.value?.riskScore
  return typeof s === 'number' ? Math.max(0, Math.min(100, s)) : 100
})

const healthColor = computed(() => {
  const s = healthScore.value
  if (s >= 80) return '#10B981'
  if (s >= 60) return '#F59E0B'
  return '#EF4444'
})

const healthLabel = computed(() => {
  const s = healthScore.value
  if (s >= 80) return '状态健康'
  if (s >= 60) return '需要关注'
  return '存在风险'
})

function shortId(id?: string) {
  if (!id) return '--'
  return id.length > 16 ? `${id.slice(0, 10)}…${id.slice(-4)}` : id
}
</script>

<style scoped>
/* ---------- 资产画像 ---------- */
.profile-card {
  display: flex;
  align-items: center;
  gap: 26px;
  padding: 20px 28px;
  flex-wrap: wrap;
}

.profile-risk {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 4px;
  min-width: 120px;
}

.risk-num {
  font-size: 24px;
  font-weight: 800;
  line-height: 1;
}

.risk-cap {
  font-size: 11px;
  color: #94A3B8;
  margin-top: 3px;
}

.risk-level {
  font-size: 12px;
  font-weight: 700;
}

.profile-divider {
  width: 1px;
  height: 72px;
  background: #EEF2F7;
}

.profile-metrics {
  display: grid;
  grid-template-columns: repeat(6, minmax(68px, 1fr));
  gap: 10px;
  flex: 1;
  min-width: 420px;
}

.metric {
  display: flex;
  flex-direction: column;
  align-items: center;
  gap: 3px;
  padding: 9px 4px;
  border-radius: 10px;
  background: #F8FAFC;
}

.metric.warn { background: #FFFBEB; }
.metric.warn .metric-value { color: #D97706; }
.metric.danger { background: #FEF2F2; }
.metric.danger .metric-value { color: #DC2626; }

.metric-value {
  font-size: 18px;
  font-weight: 800;
  color: #0F172A;
  line-height: 1;
}

.metric-label {
  font-size: 11px;
  color: #94A3B8;
}

.profile-identity {
  display: flex;
  flex-direction: column;
  gap: 5px;
  min-width: 220px;
}

.id-row {
  display: flex;
  justify-content: space-between;
  gap: 16px;
  font-size: 12px;
}

.id-row span { color: #94A3B8; }

.id-row em {
  font-style: normal;
  font-weight: 600;
  color: #334155;
  font-family: 'JetBrains Mono', 'Consolas', monospace;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
  max-width: 150px;
}

.page-header-elite {
  padding: 32px;
}

.header-main-alt {
  display: flex;
  justify-content: space-between;
  align-items: center;
}

.asset-info-wrapper {
  display: flex;
  align-items: center;
  gap: 24px;
}

.elite-avatar-glow {
  width: 64px;
  height: 64px;
  border-radius: 20px;
  background: linear-gradient(135deg, var(--primary-color), var(--primary-glow));
  display: flex;
  align-items: center;
  justify-content: center;
  box-shadow: 0 8px 16px var(--primary-glow);
}

.titles-elite h2 {
  margin: 0;
  font-size: 24px;
  font-weight: 800;
  color: var(--text-primary); /* Fixed Contrast */
}

.title-row {
  display: flex;
  align-items: center;
  gap: 16px;
  margin-bottom: 8px;
}

.status-indicator-pills {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  background: #F1F5F9;
  padding: 4px 12px;
  border-radius: 12px;
}

.status-dot-blink {
  width: 6px;
  height: 6px;
  border-radius: 50%;
  background: #94A3B8;
}

.status-dot-blink.online {
  background: #10B981;
  box-shadow: 0 0 8px #10B981;
}

.status-text {
  font-size: 11px;
  font-weight: 700;
  color: var(--text-primary);
  text-transform: uppercase;
}

.sub-badges-elite {
  display: flex;
  align-items: center;
  gap: 12px;
}

.info-tag {
  font-size: 13px;
  color: var(--text-primary);
  font-weight: 600;
}

.info-tag.secondary {
  color: var(--text-muted);
}

.divider-dot {
  width: 3px;
  height: 3px;
  border-radius: 50%;
  background: #CBD5E1;
}

.tab-content-panel {
  padding: 0;
  min-height: 500px;
}

.tab-padding {
  padding: 24px 32px;
}

.info-section-elite {
  background: var(--bg-pale);
  padding: 24px;
  border-radius: 20px;
  height: 100%;
}

.section-title {
  margin: 0 0 20px 0;
  font-size: 15px;
  font-weight: 800;
  color: var(--text-primary);
  display: flex;
  align-items: center;
  gap: 8px;
}

.section-title::before {
  content: '';
  width: 4px;
  height: 14px;
  background: var(--primary-color);
  border-radius: 2px;
}

/* 「编辑登记」按钮：靠右挂在标题行内，不占额外行高
   （绝对定位不能放在无高度父容器里，否则文字溢出卡片——这里用 margin-left:auto） */
.edit-owner-btn {
  margin-left: auto;
  font-weight: 600;
}

.owner-hint {
  margin: 0 0 16px 0;
  font-size: 12px;
  line-height: 1.7;
  color: var(--text-muted);
  background: rgba(var(--el-color-primary-rgb), 0.05);
  padding: 10px 12px;
  border-radius: 8px;
}

.owner-hint code {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  background: rgba(0, 0, 0, 0.06);
  padding: 1px 4px;
  border-radius: 3px;
}

.owner-form :deep(.el-form-item) {
  margin-bottom: 12px;
}

.table-container-elite {
  padding: 8px 16px;
}

.text-primary-bold {
  font-weight: 700;
  color: var(--text-primary);
}

.text-muted-sm {
  font-size: 13px;
  color: var(--text-muted);
}

/* 命令行列用等宽字体：路径与参数里的空格、引号、管道只有在等宽下才看得出分段 */
.cmd-cell {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  color: var(--text-secondary, var(--text-muted));
  word-break: break-all;
}

.sidebar-stat-card {
  padding: 24px;
}

.sidebar-title {
  margin: 0 0 16px 0;
  font-size: 14px;
  color: var(--text-muted);
  font-weight: 700;
}

.stat-main {
  display: flex;
  align-items: baseline;
  gap: 12px;
  margin-bottom: 20px;
}

.stat-value {
  font-size: 32px;
  font-weight: 900;
  color: var(--text-primary);
}

.stat-trend.up {
  font-size: 13px;
  color: #10B981;
  font-weight: 700;
}

.bar-progress {
  height: 6px;
  background: #F1F5F9;
  border-radius: 3px;
  overflow: hidden;
  margin-bottom: 12px;
}

.bar-fill {
  height: 100%;
  background: var(--primary-color);
  border-radius: 3px;
}

.stat-lbl-sm {
  font-size: 12px;
  color: var(--text-muted);
}

.score-circle-wrapper {
  display: flex;
  justify-content: center;
  padding: 20px 0;
}

.score-circle {
  width: 100px;
  height: 100px;
  border-radius: 50%;
  background: white;
  box-shadow: 0 0 24px rgba(79, 70, 229, 0.1);
  display: flex;
  flex-direction: column;
  align-items: center;
  justify-content: center;
  border: 6px solid #F1F5F9;
}

.score-num {
  font-size: 32px;
  font-weight: 900;
  color: var(--primary-color);
}

.score-unit {
  font-size: 11px;
  font-weight: 700;
  color: #10B981;
}

.score-risk-list {
  list-style: none;
  padding: 0;
  margin: 16px 0 0 0;
}

.score-risk-list li {
  display: flex;
  align-items: center;
  gap: 10px;
  font-size: 13px;
  margin-bottom: 8px;
  color: var(--text-primary);
  font-weight: 600;
}

.bullet {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.bullet.warn { background: #F59E0B; }
.bullet.secure { background: #10B981; }

.pagination-sub {
  padding: 24px 0;
  display: flex;
  justify-content: flex-end;
}

:deep(.elite-tabs .el-tabs__nav-wrap::after) {
  display: none;
}

:deep(.elite-tabs .el-tabs__header) {
  margin-bottom: 0;
  padding: 0 32px;
  border-bottom: 1px solid var(--card-border);
}

:deep(.elite-tabs .el-tabs__item) {
  height: 60px;
  font-weight: 700;
  color: var(--text-muted);
}

:deep(.elite-tabs .el-tabs__item.is-active) {
  color: var(--primary-color);
}

:deep(.elite-desc .el-descriptions__label) {
  color: var(--text-muted);
  font-weight: 600;
}

:deep(.elite-desc .el-descriptions__content) {
  color: var(--text-primary);
  font-weight: 700;
}

/* Mode Switcher & Time Machine Elite Styles */
.mode-switcher-elite {
  display: flex;
  background: #F1F5F9;
  padding: 4px;
  border-radius: 14px;
  border: 1px solid #E2E8F0;
  gap: 4px;
}

.mode-pill {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 8px 16px;
  border-radius: 10px;
  cursor: pointer;
  transition: all 0.3s cubic-bezier(0.4, 0, 0.2, 1);
  font-size: 13px;
  font-weight: 700;
  color: #64748B;
  position: relative;
}

.mode-pill .el-icon {
  font-size: 16px;
}

/* Audit Filter Elite Styles */
.elite-date-range-picker {
  background: var(--bg-pale) !important;
  border-radius: 12px !important;
  border: 1px solid var(--card-border) !important;
  box-shadow: 0 2px 8px rgba(0, 0, 0, 0.05) !important;
  transition: all 0.3s ease;
}

.elite-date-range-picker:hover {
  border-color: var(--primary-glow) !important;
  box-shadow: 0 4px 12px rgba(79, 70, 229, 0.1) !important;
}

:deep(.elite-date-range-picker .el-range-input) {
  background: transparent !important;
  font-weight: 600;
  color: var(--text-primary);
}

:deep(.elite-date-range-picker .el-range-separator) {
  color: var(--text-muted);
}

.tab-header-actions {
  padding: 8px 12px;
  background: rgba(248, 250, 252, 0.5);
  border-radius: 16px;
  backdrop-filter: blur(4px);
}

.mode-pill:hover {
  background: white;
  color: var(--primary-color);
}

.mode-pill.active {
  background: white;
  color: var(--primary-color);
  box-shadow: 0 4px 12px rgba(0, 0, 0, 0.05);
}

.mode-pill.warning.active {
  color: #D97706;
  background: #FFFBEB;
}

.pulse-warning {
  position: absolute;
  top: 6px;
  right: 6px;
  width: 6px;
  height: 6px;
  background: #F59E0B;
  border-radius: 50%;
  box-shadow: 0 0 0 0 rgba(245, 158, 11, 0.7);
  animation: pulse-warning 2s infinite;
}

@keyframes pulse-warning {
  0% { transform: scale(0.95); box-shadow: 0 0 0 0 rgba(245, 158, 11, 0.7); }
  70% { transform: scale(1); box-shadow: 0 0 0 8px rgba(245, 158, 11, 0); }
  100% { transform: scale(0.95); box-shadow: 0 0 0 0 rgba(245, 158, 11, 0); }
}

.time-picker-popover {
  margin-left: 12px;
  animation: slideInLeft 0.3s ease-out;
}

@keyframes slideInLeft {
  from { opacity: 0; transform: translateX(-10px); }
  to { opacity: 1; transform: translateX(0); }
}

.elite-date-picker-mini {
  width: 200px !important;
}

.history-banner {
  margin-top: 20px;
  padding: 14px 24px;
  background: linear-gradient(90deg, rgba(255, 251, 235, 0.9) 0%, rgba(254, 243, 199, 0.9) 100%);
  border: 1px solid #FDE68A;
  border-radius: 12px;
  color: #92400E;
  font-size: 14px;
  display: flex;
  align-items: center;
  backdrop-filter: blur(10px);
  box-shadow: 0 4px 12px rgba(245, 158, 11, 0.1);
}

/* Animations */
@keyframes slideDown {
  from { opacity: 0; transform: translateY(-10px); }
  to { opacity: 1; transform: translateY(0); }
}

.fade-enter-active, .fade-leave-active {
  transition: opacity 0.3s ease;
}
.fade-enter-from, .fade-leave-to {
  opacity: 0;
}

.slide-down-enter-active, .slide-down-leave-active {
  transition: all 0.4s ease;
}
.slide-down-enter-from, .slide-down-leave-to {
  opacity: 0;
  transform: translateY(-20px);
}

/* ==========================================================================
   流量 / DNS 审计
   原来两个标签页只有一个裸表格和一个时间轴：没有汇总、没有空态原因，
   数据没上来时用户只会看到一片空白。这里补齐"先给结论、再给明细、空态讲原因"。
   ========================================================================== */
.audit-title {
  display: flex;
  align-items: baseline;
  gap: 10px;
  flex-wrap: wrap;
}

.at-main {
  font-size: 13.5px;
  font-weight: 700;
  color: var(--text-primary);
}

.at-sub {
  font-size: 11.5px;
  color: var(--text-light);
}

.live-hint {
  margin-left: 6px;
  padding: 1px 7px;
  border-radius: 999px;
  background: var(--tone-green-soft);
  border: 1px solid var(--tone-green-line);
  color: #047857;
  font-size: 10.5px;
  font-weight: 600;
}

.audit-strip {
  display: flex;
  gap: 10px;
  flex-wrap: wrap;
  margin-bottom: 14px;
  padding: 12px 14px;
  border-radius: var(--radius-md);
  background: #F8FAFC;
  border: 1px solid #EEF2F7;
}

.as-i {
  min-width: 92px;
  padding-right: 14px;
  border-right: 1px solid #E8EDF4;
}

.as-i:last-child {
  border-right: none;
  padding-right: 0;
}

.as-i.wide {
  flex: 1;
  min-width: 180px;
}

.as-i span {
  display: block;
  font-size: 11px;
  color: var(--text-light);
  margin-bottom: 3px;
}

.as-i b {
  font-size: 16px;
  font-weight: 800;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
  letter-spacing: -0.01em;
}

.as-i b.mono {
  font-size: 12.5px;
  font-weight: 600;
}

.as-i b.proto {
  display: flex;
  gap: 8px;
  flex-wrap: wrap;
  font-size: 12px;
  font-weight: 600;
}

.as-i b.proto em {
  font-style: normal;
  padding: 1px 8px;
  border-radius: 6px;
  background: #EEF2FF;
  color: #4338CA;
  font-variant-numeric: tabular-nums;
}

.mono {
  font-family: 'JetBrains Mono', ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12px;
  letter-spacing: -0.01em;
}

.port {
  color: var(--text-light);
  font-weight: 500;
}

.svc-tag {
  margin-left: 8px;
  padding: 0 6px;
  border-radius: 5px;
  background: #F1F5F9;
  color: var(--text-muted);
  font-size: 10.5px;
  font-weight: 600;
  vertical-align: 1px;
}

.count-cell {
  font-variant-numeric: tabular-nums;
  font-weight: 700;
  color: var(--text-primary);
}

.sess-cell {
  font-variant-numeric: tabular-nums;
  color: var(--text-muted);
}

/* 探针状态卡：把原来写死的“99.8% 活跃度”换成可核对的心跳与采集事实 */
.probe-state {
  display: flex;
  align-items: center;
  gap: 8px;
  margin-bottom: 10px;
}

.ps-dot {
  width: 8px;
  height: 8px;
  border-radius: 50%;
  background: #94A3B8;
}

.ps-dot.on {
  background: #10B981;
  box-shadow: 0 0 0 3px rgba(16, 185, 129, 0.16);
}

.probe-state b {
  font-size: 15px;
  font-weight: 800;
  color: var(--text-primary);
}

.ps-ver {
  margin-left: auto;
  font-size: 10.5px;
  font-weight: 600;
  color: var(--text-muted);
  background: #F1F5F9;
  border-radius: 5px;
  padding: 1px 6px;
}

.ps-rows {
  border-top: 1px dashed #E2E8F0;
  padding-top: 8px;
}

.ps-row {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 10px;
  padding: 3px 0;
  font-size: 11.5px;
  color: var(--text-muted);
}

.ps-row b {
  font-weight: 600;
  color: var(--text-secondary);
  font-variant-numeric: tabular-nums;
  text-align: right;
}

.ps-row b.mute {
  color: var(--text-light);
  font-weight: 500;
}

.ps-tip {
  margin: 8px 0 0;
  font-size: 10.5px;
  line-height: 1.6;
  color: var(--text-light);
}

/* 空态 */
.audit-empty {
  display: flex;
  flex-direction: column;
  align-items: center;
  text-align: left;
  padding: 36px 24px 40px;
}

.ae-icon {
  font-size: 30px;
  color: #CBD5E1;
  margin-bottom: 12px;
}

.ae-title {
  font-size: 14px;
  font-weight: 700;
  color: var(--text-secondary);
  margin-bottom: 10px;
}

.ae-list {
  margin: 0;
  padding: 0;
  list-style: none;
  max-width: 620px;
}

.ae-list li {
  position: relative;
  padding-left: 16px;
  font-size: 12px;
  line-height: 1.8;
  color: var(--text-muted);
}

.ae-list li::before {
  content: '';
  position: absolute;
  left: 2px;
  top: 9px;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: #CBD5E1;
}

.ae-list b {
  color: var(--text-secondary);
  font-weight: 700;
}

/* DNS：左时间轴 + 右高频域名 */
.dns-layout {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 260px;
  gap: 16px;
  align-items: start;
}

.dns-main {
  min-width: 0;
}

.dns-timeline-container {
  max-height: 460px;
  overflow-y: auto;
  padding: 4px 6px 0 2px;
}

.dns-timeline-card {
  border: 1px solid #EEF2F7 !important;
  border-radius: 10px !important;
  box-shadow: none !important;
  background: #FCFDFF !important;
}

.dns-timeline-card :deep(.el-card__body) {
  padding: 8px 12px;
}

.dns-query-item {
  display: flex;
  align-items: center;
  gap: 8px;
}

.dq-icon {
  color: var(--primary-color);
  flex-shrink: 0;
}

.dq-name {
  font-family: 'JetBrains Mono', ui-monospace, SFMono-Regular, Menlo, monospace;
  font-size: 12.5px;
  font-weight: 600;
  color: var(--text-primary);
  letter-spacing: -0.01em;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.dq-flag {
  margin-left: auto;
  flex-shrink: 0;
  font-size: 10.5px;
  font-weight: 700;
  padding: 0 6px;
  border-radius: 5px;
  border: 1px solid transparent;
}

.dq-flag.know {
  color: #4338CA;
  background: var(--tone-indigo-soft);
  border-color: var(--tone-indigo-line);
}

.dq-flag.warn {
  color: #B45309;
  background: var(--tone-amber-soft);
  border-color: var(--tone-amber-line);
}

.dq-flag.mute {
  color: var(--text-light);
  background: #F8FAFC;
  border-color: #E9EEF5;
}

.dns-side {
  padding: 12px 14px 10px;
  border-radius: var(--radius-md);
  background: #F8FAFC;
  border: 1px solid #EEF2F7;
}

.ds-title {
  display: flex;
  align-items: baseline;
  justify-content: space-between;
  gap: 8px;
  font-size: 12.5px;
  font-weight: 700;
  color: var(--text-primary);
  margin-bottom: 10px;
}

.ds-title span {
  font-size: 10.5px;
  font-weight: 500;
  color: var(--text-light);
}

.ds-row {
  display: grid;
  grid-template-columns: minmax(0, 1fr) 42px 26px;
  align-items: center;
  gap: 6px;
  padding: 4px 0;
}

.ds-name {
  font-size: 11.5px;
  color: var(--text-secondary);
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.ds-bar {
  height: 4px;
  border-radius: 999px;
  background: #E8EDF4;
  overflow: hidden;
}

.ds-bar i {
  display: block;
  height: 100%;
  border-radius: inherit;
  background: linear-gradient(90deg, #A5B4FC, #4F46E5);
}

.ds-row b {
  font-size: 11.5px;
  color: var(--text-primary);
  text-align: right;
  font-variant-numeric: tabular-nums;
}

.ds-foot {
  margin-top: 10px;
  padding-top: 8px;
  border-top: 1px dashed #E2E8F0;
  font-size: 10.5px;
  color: var(--text-light);
}

@media (max-width: 1200px) {
  .dns-layout {
    grid-template-columns: minmax(0, 1fr);
  }
  .dns-side {
    display: none;
  }
}

/* ---------------- 七表统一查询栏 ---------------- */

.tab-search-bar {
  display: flex;
  align-items: center;
  gap: 12px;
  margin-bottom: 12px;
}

.tab-search-input {
  max-width: 340px;
}

.tsb-hint {
  font-size: 12px;
  color: var(--text-muted);
  font-variant-numeric: tabular-nums;
  white-space: nowrap;
}

/* ---------------- 外设详情抽屉 ---------------- */
.usb-insert-count {
  font-weight: 700;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
}

.usb-detail-panel {
  display: flex;
  flex-direction: column;
  gap: 2px;
}

.udp-row {
  display: flex;
  align-items: flex-start;
  gap: 12px;
  padding: 10px 0;
  border-bottom: 1px dashed #EEF1F6;
}

.udp-row:last-child {
  border-bottom: none;
}

.udp-block {
  flex-direction: column;
  gap: 6px;
}

.udp-k {
  flex: 0 0 76px;
  font-size: 12.5px;
  color: var(--text-muted);
}

.udp-v {
  flex: 1;
  font-size: 13px;
  color: var(--text-primary);
  word-break: break-all;
}

/* 硬件 ID 与原始快照：等宽字体 + 可换行，长 PNP 路径不被截断 */
.udp-code {
  display: block;
  width: 100%;
  margin: 0;
  padding: 8px 10px;
  background: #F6F8FB;
  border-radius: 6px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 11.5px;
  line-height: 1.6;
  color: var(--text-secondary, #475569);
  word-break: break-all;
  white-space: pre-wrap;
  max-height: 260px;
  overflow: auto;
}
</style>
