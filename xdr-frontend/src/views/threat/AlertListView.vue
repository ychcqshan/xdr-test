<template>
  <div class="page-main">
    <!-- Elite Header & Filters -->
    <div class="bento-card page-header-elite mb-10 entrance-stagger" style="--delay: 0.1s">
      <div class="header-main">
        <div class="title-section">
          <div class="title-with-dot">
            <span class="pulse-dot warning"></span>
            <h3>威胁告警中心</h3>
          </div>
          <p class="subtitle-elite">实时监控、分析并响应全网威胁事件</p>
        </div>
        <div class="header-actions">
          <el-button
            class="elite-button secondary"
            :loading="exporting"
            @click="exportCsv"
          >
            <el-icon><Download /></el-icon> 导出
          </el-button>
          <el-button type="primary" plain class="elite-button" @click="loadData">
            <el-icon><Refresh /></el-icon> 刷新事件
          </el-button>
        </div>
      </div>
      
      <div class="divider-elite"></div>

      <!-- 统一查询条：条件覆盖列表要素（关键词 / 级别 / 状态 / 类型 / 终端 / 单位 / 责任人 / 时间）。
           改造前这里是 8 个手写 el-form-item，与资产页、基线页各写一套，宽度与间距都不一致。 -->
      <FilterBar
        :fields="filterFields"
        v-model="filters"
        v-model:timeValue="timeValue"
        @search="search"
        @reset="resetFilters"
      />
    </div>

    <!-- Alert Table (Elite Bento) -->
    <div class="bento-card entrance-stagger" style="--delay: 0.2s">
      <div class="card-header-elite border-header">
        <div class="header-labels">
          <h3>{{ viewMode === 'group' ? '事件归并视图' : '事件响应列表' }}</h3>
          <span class="count-badge">
            {{ viewMode === 'group' ? `共 ${total} 组事件` : `共 ${total} 个记录` }}
          </span>
          <!-- 视图切换：默认按条，需要看"同一问题反复发生"时切到归并视图 -->
          <el-radio-group v-model="viewMode" size="small" class="view-switch" @change="onViewChange">
            <el-radio-button value="list">明细</el-radio-button>
            <el-radio-button value="group">按事件</el-radio-button>
          </el-radio-group>
        </div>
        <!-- 批量操作栏：只在有勾选时出现，避免常态占用视线 -->
        <div v-if="selectedIds.length" class="batch-bar">
          <span class="batch-count">已选 {{ selectedIds.length }} 条</span>
          <el-button size="small" class="elite-button" @click="batchStatus('ACKNOWLEDGED')">标记已确认</el-button>
          <el-button size="small" type="primary" class="elite-button" @click="batchStatus('RESOLVED')">标记已解决</el-button>
          <el-button size="small" class="elite-button secondary" @click="batchStatus('IGNORED')">误报忽略</el-button>
          <el-button size="small" text @click="clearSelection">取消</el-button>
        </div>
      </div>

      <div class="table-wrapper-elite">
        <!-- ===================== 明细视图 ===================== -->
        <el-table
          v-if="viewMode === 'list'"
          :data="alerts"
          v-loading="loading"
          class="elite-table no-border-table"
          row-key="id"
          @selection-change="onSelectionChange"
        >          <!-- 多选列固定左侧：列表可横向滚动时勾选框始终可见 -->
          <el-table-column type="selection" width="46" fixed="left" reserve-selection />
          <!-- show-overflow-tooltip 让标题单行省略、悬浮看全文：
               允许折行会让每行高度随标题长度参差，十几行列表扫读时很费眼。 -->
          <el-table-column prop="title" label="威胁事件名称" min-width="150" show-overflow-tooltip>
            <template #default="{ row }">
              <!--
                标题本身就是"查看详情"的入口。
                此前详情只能从右侧一个没有文字的显示器图标进入，tooltip 还叫
                「情报详情分析」——没人会想到去点它。列表里最想点的东西就是标题，
                让它可点，是最符合直觉的做法；右侧按钮保留给"明确知道要干什么"的人。
              -->
              <div class="event-title-cell is-clickable" @click="showDetail(row)">
                <span class="event-title-text">{{ row.title }}</span>
                <span class="event-id-sub">
                  <el-tag size="small" effect="plain" class="type-tag">{{ threatLabel(row.threatType) }}</el-tag>
                  <span class="type-raw">{{ row.threatType }}</span>
                </span>
              </div>
            </template>
          </el-table-column>
          
          <!--
            危险指数 / 响应状态各只需放下「高危」「待处理」这类 3-5 字短词（实测内容宽 22 / 33，
            加内边距 24 后 68 就够），此前各占 120，两条加起来白占了 104px。
            而表格 9 列总宽一度到 1314，容器只有 1058，于是在默认滚动位置（scrollLeft=0）
            固定右列会盖住「发现时间」，看起来像"列被挤没了"——实际是横向滚不动的错觉，
            滚动条在 1058 宽里要滑 256px 才看得到时间。把短词列的余量收回来喂给表格总宽，
            才是不让固定列遮挡的正解；单纯调「管理操作」的 120/128/150 只会在别处挤出新问题。
          -->
          <el-table-column prop="level" label="危险指数" min-width="86">
            <template #default="{ row }">
              <div class="severity-pill" :class="row.level.toLowerCase()">
                <span class="severity-indicator"></span>
                {{ levelLabel(row.level) }}
              </div>
            </template>
          </el-table-column>

          <el-table-column prop="status" label="响应状态" min-width="92">
            <template #default="{ row }">
              <el-tag :type="statusTagType(row.status)" effect="light" class="elite-tag">
                {{ statusLabel(row.status) }}
              </el-tag>
            </template>
          </el-table-column>

          <el-table-column label="受影响终端" min-width="116">
            <template #default="{ row }">
              <div class="endpoint-cell">
                <span class="endpoint-ip">{{ row.ipAddress || '—' }}</span>
                <span class="endpoint-host">{{ row.hostname || shortAgentId(row.agentId) }}</span>
              </div>
            </template>
          </el-table-column>

          <!-- 单位路径允许折行（两行：86 / 78px），比单行串 166px 省 54px。
               原来挂 show-overflow-tooltip 单行省略，用户必须悬停才知道上级单位，
               而单位恰恰是"这条告警该找谁"的关键信息，宁可让它占两行。 -->
          <el-table-column label="所属单位" min-width="108">
            <template #default="{ row }">
              <span class="unit-cell">{{ unitPath(row) }}</span>
            </template>
          </el-table-column>
          <!-- 104 而不是 100：真实文本「人工填写用户」量到 78px，
               单元格两侧各 12px 内边距后只剩 76px，差 2px 就折成人/工…这种最难看的样子。
               多给 4px 换回一整行，代价从「所属单位」的余量里出。 -->
          <el-table-column label="责任人" min-width="102">
            <template #default="{ row }">
              <span>{{ row.responsiblePerson || '未登记' }}</span>
            </template>
          </el-table-column>

          <el-table-column prop="createdAt" label="发现时间" min-width="104">
            <!-- 日期与时间分两行：单行串「2026-12-26T15:03:02」实测 121px，
                 折成 66px + 61px 两行后 110px 就放得下，省出来的宽度还给标题列。 -->
            <template #default="{ row }">
              <div class="time-cell">
                <span class="time-date">{{ fmtDate(row.createdAt) }}</span>
                <span class="time-clock">{{ fmtClock(row.createdAt) }}</span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="管理操作" width="112" fixed="right" align="center">
            <template #default="{ row }">
              <div class="action-icons">
                <!-- 入口改成有文字的主按钮：显示器图标 +「情报详情分析」这两个词都不指向"详情" -->
                <el-button size="small" text class="detail-btn" @click="showDetail(row)">
                  <el-icon><Document /></el-icon>详情
                </el-button>
                <el-dropdown trigger="click" class="ml-2">
                  <el-tooltip content="更多处置动作" placement="top">
                    <el-button circle size="small" aria-label="更多处置动作">
                      <el-icon><MoreFilled /></el-icon>
                    </el-button>
                  </el-tooltip>
                  <template #dropdown>
                    <el-dropdown-menu class="elite-dropdown-menu">
                      <el-dropdown-item v-if="row.status === 'NEW'" @click="handleAlert(row.id, 'ACKNOWLEDGED')">
                        <el-icon><Check /></el-icon>标记已读
                      </el-dropdown-item>
                      <el-dropdown-item v-if="row.status !== 'RESOLVED'" @click="handleAlert(row.id, 'RESOLVED')">
                        <el-icon><Select /></el-icon>标记已解决
                      </el-dropdown-item>
                      <el-dropdown-item class="text-danger" @click="handleAlert(row.id, 'IGNORED')">
                        <el-icon><Warning /></el-icon>误报忽略
                      </el-dropdown-item>
                    </el-dropdown-menu>
                  </template>
                </el-dropdown>
              </div>
            </template>
          </el-table-column>
        </el-table>

        <!-- ===================== 事件归并视图 =====================
             用来回答"同一问题是否反复发生"：同样一批告警按 终端+类型+标题 聚合后，
             193 条「基线偏差告警: PROCESS」会显示成 1 行「出现 193 次 / 持续 2 天」。
             勾选与批量处置只在明细视图提供 —— 归并行的 id 是"代表告警"，
             批量改状态若按组 id 执行会语义不明（改一组里的哪条？）。 -->
        <el-table
          v-else
          :data="groups"
          v-loading="loading"
          class="elite-table no-border-table"
          row-key="sampleId"
        >
          <el-table-column label="事件（终端 + 类型 + 标题）" min-width="300" show-overflow-tooltip>
            <template #default="{ row }">
              <div class="event-title-cell is-clickable" @click="showEventDetail(row)">
                <span class="event-title-text">{{ row.title }}</span>
                <span class="event-id-sub">
                  <el-tag size="small" effect="plain" class="type-tag">{{ threatLabel(row.threatType) }}</el-tag>
                  <span class="type-raw">{{ row.agentId }}</span>
                </span>
              </div>
            </template>
          </el-table-column>

          <el-table-column label="最高级别" width="110">
            <template #default="{ row }">
              <div class="severity-pill" :class="String(row.maxLevel || '').toLowerCase()">
                <span class="severity-indicator"></span>
                {{ levelLabel(row.maxLevel) }}
              </div>
            </template>
          </el-table-column>

          <!-- 出现次数是这个视图的核心：它是"反复发生"的直接证据 -->
          <el-table-column label="出现次数" width="110" align="center">
            <template #default="{ row }">
              <span class="occur-badge">{{ row.occurrences }}</span>
            </template>
          </el-table-column>

          <el-table-column label="活跃天数" width="100" align="center">
            <template #default="{ row }">
              <span>{{ row.activeDays }} 天</span>
            </template>
          </el-table-column>

          <el-table-column label="待处理" width="90" align="center">
            <template #default="{ row }">
              <span :class="{ 'pending-warn': row.pendingCount > 0 }">{{ row.pendingCount }}</span>
            </template>
          </el-table-column>

          <el-table-column label="首次出现" width="170">
            <template #default="{ row }">
              <span class="time-mono">{{ fmtTime(row.firstSeen) }}</span>
            </template>
          </el-table-column>

          <el-table-column label="最近出现" width="170">
            <template #default="{ row }">
              <span class="time-mono">{{ fmtTime(row.lastSeen) }}</span>
            </template>
          </el-table-column>

          <el-table-column label="操作" width="110" fixed="right" align="center">
            <template #default="{ row }">
              <!--
                「详情」在归并视图里打开的是**事件**详情（含全部明细），
                不是组内某一条样本 —— 用户在这里问的是"这个事件究竟发生了多少次"。
                单条告警的完整情报从事件详情里再往里点。
              -->
              <el-button size="small" text class="elite-button" @click="showEventDetail(row)">
                详情
              </el-button>
            </template>
          </el-table-column>
        </el-table>
      </div>

      <div class="pagination-container">
        <el-pagination
          v-model:current-page="page"
          v-model:page-size="pageSize"
          :total="total"
          :page-sizes="[20, 50, 100]"
          layout="total, sizes, prev, pager, next"
          class="elite-pagination"
          @change="loadData"
        />
      </div>
    </div>

    <!-- ===================== 事件详情：一个事件 → 它的全部明细 =====================
         归并视图的每一行代表"同一个问题发生了 N 次"。点进来必须能看到这 N 次
         分别是哪几次、各在什么时候、处理到哪一步，否则归并就只是一张统计表。 -->
    <el-dialog v-model="eventDialogVisible" title="事件详情" width="1000px" class="elite-dialog" top="6vh">
      <template v-if="currentEvent">
        <div class="elite-detail-content event-dialog-body">
          <!-- 事件头：标题 + 归属终端。颜色沿用该事件的最高级别 -->
          <div class="detail-hero" :class="String(currentEvent.maxLevel || '').toLowerCase()">
            <el-icon size="40"><WarningFilled /></el-icon>
            <div class="hero-info">
              <h4>{{ currentEvent.title }}</h4>
              <p>
                {{ threatLabel(currentEvent.threatType) }} ·
                {{ currentEvent.agentId }}
              </p>
            </div>
          </div>

          <!-- 汇总条：这几个数字就是列表行上的那几个，进来必须一致 -->
          <div class="event-summary">
            <div class="summary-cell">
              <span class="summary-num">{{ currentEvent.occurrences }}</span>
              <span class="summary-label">累计发生</span>
            </div>
            <div class="summary-cell">
              <span class="summary-num" :class="{ 'pending-warn': currentEvent.pendingCount > 0 }">
                {{ currentEvent.pendingCount }}
              </span>
              <span class="summary-label">待处理</span>
            </div>
            <div class="summary-cell">
              <span class="summary-num">{{ currentEvent.activeDays }}</span>
              <span class="summary-label">活跃天数</span>
            </div>
            <div class="summary-cell wide">
              <span class="summary-num">{{ levelLabel(currentEvent.maxLevel) }}</span>
              <span class="summary-label">最高级别</span>
            </div>
            <div class="summary-cell wide">
              <span class="summary-num">{{ fmtTime(currentEvent.firstSeen) }}</span>
              <span class="summary-label">首次出现</span>
            </div>
            <div class="summary-cell wide">
              <span class="summary-num">{{ fmtTime(currentEvent.lastSeen) }}</span>
              <span class="summary-label">最近出现</span>
            </div>
          </div>

          <!-- 明细清单：这个事件下的每一次发生 -->
          <div class="evidence-block mt-6">
            <div class="evidence-title">
              <el-icon><Document /></el-icon>
              <span>事件明细</span>
              <el-tag v-if="eventTotal" size="small" effect="plain">
                共 {{ eventTotal }} 条
              </el-tag>
              <!-- 条数与汇总不一致时明确指出：这可能真的发生（归并行是打开瞬间的快照，
                   期间又有新告警落库），但也可能是筛选口径不一致的 bug。
                   与其让用户自己发现数字对不上，不如在这里讲明白。 -->
              <span
                v-if="eventTotal && eventTotal !== currentEvent.occurrences"
                class="sum-diff"
                :title="`归并行显示 ${currentEvent.occurrences} 次，明细 ${eventTotal} 条。打开事件期间可能有新告警写入。`"
              >
                与汇总的 {{ currentEvent.occurrences }} 次不一致
              </span>
            </div>

            <el-table
              :data="eventMembers"
              v-loading="eventLoading"
              size="small"
              class="event-member-table"
              :max-height="360"
            >
              <el-table-column label="发现时间" width="150">
                <template #default="{ row }">
                  <span class="time-mono">{{ fmtTime(row.createdAt) }}</span>
                </template>
              </el-table-column>
              <el-table-column label="级别" width="86">
                <template #default="{ row }">
                  <div class="severity-pill mini" :class="row.level.toLowerCase()">
                    {{ levelLabel(row.level) }}
                  </div>
                </template>
              </el-table-column>
              <el-table-column label="状态" width="92">
                <template #default="{ row }">
                  <el-tag :type="statusTagType(row.status)" effect="light" class="elite-tag">
                    {{ statusLabel(row.status) }}
                  </el-tag>
                </template>
              </el-table-column>
              <el-table-column prop="description" label="描述" min-width="220" show-overflow-tooltip>
                <template #default="{ row }">
                  <span class="member-desc">{{ row.description || '—' }}</span>
                </template>
              </el-table-column>
              <el-table-column label="" width="86" align="right">
                <template #default="{ row }">
                  <!-- 每条明细都能钻进它自己的完整情报（证据链、原始 JSON、取证） -->
                  <el-button size="small" text class="detail-btn" @click="openMemberDetail(row)">
                    证据
                  </el-button>
                </template>
              </el-table-column>
            </el-table>

            <div v-if="eventTotal > eventPageSize" class="pagination-container in-dialog">
              <el-pagination
                v-model:current-page="eventPage"
                v-model:page-size="eventPageSize"
                :total="eventTotal"
                :page-sizes="[10, 20, 50]"
                layout="total, sizes, prev, pager, next"
                class="elite-pagination"
                small
                @change="loadEventMembers"
              />
            </div>

            <!-- 空态必须说清原因：是"这个事件被筛没了"还是"接口没返回"，含义完全不同 -->
            <div v-if="!eventLoading && !eventMembers.length" class="evidence-empty">
              当前筛选条件下没有该事件的明细记录。
            </div>
          </div>
        </div>
      </template>
      <template #footer>
        <div class="dialog-footer">
          <el-button @click="eventDialogVisible = false">关闭</el-button>
        </div>
      </template>
    </el-dialog>

    <!-- Alert Detail (Elite) -->
    <el-dialog v-model="dialogVisible" title="告警情报详情" width="860px" class="elite-dialog">
      <template v-if="currentAlert">
        <div class="elite-detail-content">
          <div class="detail-hero" :class="currentAlert.level.toLowerCase()">
            <el-icon size="40"><WarningFilled /></el-icon>
            <div class="hero-info">
              <h4>{{ currentAlert.title }}</h4>
              <p>{{ profile.label }} · {{ currentAlert.agentId }}</p>
            </div>
          </div>

          <!-- 威胁是什么 + 判定依据：先讲清楚"发生了什么、凭什么判定"，再谈证据 -->
          <div class="threat-block mt-6">
            <div class="threat-what">{{ profile.what }}</div>
            <ul v-if="profile.basis.length" class="basis-list">
              <li v-for="(b, i) in profile.basis" :key="i">
                <span class="basis-dot"></span>
                <span>{{ b }}</span>
              </li>
            </ul>
          </div>

          <el-descriptions :column="3" class="mt-4 elite-descriptions">
            <el-descriptions-item label="严重级别">
              <div class="severity-pill mini" :class="currentAlert.level.toLowerCase()">{{ levelLabel(currentAlert.level) }}</div>
            </el-descriptions-item>
            <el-descriptions-item label="当前状态">{{ statusLabel(currentAlert.status) }}</el-descriptions-item>
            <el-descriptions-item label="发现时间">{{ currentAlert.createdAt }}</el-descriptions-item>
          </el-descriptions>

          <!-- 证据明细：按告警类型分别渲染，原始 JSON 收在折叠面板里备查 -->
          <div class="evidence-block mt-6">
            <div class="evidence-title">
              <el-icon><Document /></el-icon>
              <span>证据明细</span>
              <el-tag v-if="currentAlert.threatType === 'BASELINE_VIOLATION' && diffTotal" size="small" type="warning" effect="plain">
                {{ diffTotal }} 项偏差
              </el-tag>
              <el-tag v-else-if="findings.length" size="small" type="warning" effect="plain">
                {{ findings.length }} 项异常
              </el-tag>
            </div>

            <div v-if="detailLoading" class="evidence-empty">正在读取原始事件…</div>

            <template v-else-if="alertEvent">
              <!-- 基线偏差：新增/消失/变更三类，逐条给出名称与定位 -->
              <div v-if="diffRows.length" class="evidence-section">
                <div class="diff-summary">
                  <span class="diff-chip added">新增 {{ diffStat.added }}</span>
                  <span class="diff-chip removed">消失 {{ diffStat.removed }}</span>
                  <span class="diff-chip modified">变更 {{ diffStat.modified }}</span>
                  <span class="diff-hint">条目 = 基线冻结后新出现 / 已消失 / 内容被改动</span>
                </div>
                <el-table :data="diffRows.slice(0, DIFF_MAX)" size="small" class="diff-table" :max-height="260">
                  <el-table-column label="变化" width="78">
                    <template #default="{ row }">
                      <el-tag size="small" :type="row.kind === 'added' ? 'danger' : row.kind === 'removed' ? 'info' : 'warning'" effect="light">
                        {{ row.kind === 'added' ? '新增' : row.kind === 'removed' ? '消失' : '变更' }}
                      </el-tag>
                    </template>
                  </el-table-column>
                  <el-table-column prop="name" label="名称" min-width="130" show-overflow-tooltip />
                  <el-table-column prop="path" label="路径 / 协议" min-width="220" show-overflow-tooltip>
                    <template #default="{ row }">
                      <span class="mono">{{ row.path || '-' }}</span>
                    </template>
                  </el-table-column>
                  <el-table-column prop="pid" label="PID" width="80" />
                  <el-table-column v-if="diffHasNote" prop="note" label="变更内容" min-width="160" show-overflow-tooltip>
                    <template #default="{ row }">
                      <span class="mono text-muted-sm">{{ row.note || '-' }}</span>
                    </template>
                  </el-table-column>
                </el-table>
                <div v-if="diffRows.length > 5" class="evidence-more">
                  共 {{ diffRows.length }} 项，表格内可滚动查看{{ diffRows.length > DIFF_MAX ? `（已截取前 ${DIFF_MAX} 项）` : '' }}；完整数据见下方原始 JSON
                </div>
              </div>

              <!-- 取证报告：把 isSuspicious 的条目抽出来，这是"具体日志"的核心 -->
              <div v-if="findings.length" class="evidence-section">
                <div class="evidence-section-title">异常条目</div>
                <div v-for="(f, i) in findings" :key="i" class="finding-item">
                  <span class="finding-dim">{{ f.dim }}</span>
                  <div class="finding-body">
                    <div class="finding-name">{{ f.name }}</div>
                    <div v-if="f.desc" class="finding-desc">{{ f.desc }}</div>
                  </div>
                </div>
                <div v-if="findingsTruncated" class="evidence-more">
                  共 {{ findingsTotal }} 项，已展示前 {{ findings.length }} 项，完整内容见下方原始 JSON
                </div>
              </div>

              <!-- 脚本块等内容型证据：单列一段可读文本 -->
              <div v-if="payloadText" class="evidence-section">
                <div class="evidence-section-title">{{ payloadLabel }}</div>
                <pre class="payload-text">{{ payloadText }}</pre>
              </div>

              <!-- 运行时告警：命令行/进程/用户等关键字段 -->
              <el-descriptions v-if="eventFacts.length" :column="1" size="small" border class="fact-table">
                <el-descriptions-item v-for="f in eventFacts" :key="f.label" :label="f.label">
                  <span class="fact-value">{{ f.value }}</span>
                </el-descriptions-item>
              </el-descriptions>

              <el-collapse v-if="rawJson" class="raw-collapse mt-3">
                <el-collapse-item title="原始事件 JSON（调试用）" name="raw">
                  <pre class="raw-json">{{ rawJson }}</pre>
                </el-collapse-item>
              </el-collapse>
            </template>

            <div v-else class="evidence-empty">
              该告警未携带原始事件数据（历史数据或 Agent 未上报 rawEvent），仅能依据上方判定依据判断。
            </div>
          </div>
        </div>
      </template>
      <template #footer>
        <div class="dialog-footer">
          <el-button @click="dialogVisible = false">关闭</el-button>
          <el-button type="primary" :loading="triggering" @click="handleForensics">
            <el-icon class="mr-1"><Aim /></el-icon>
            调查取证
          </el-button>
        </div>
      </template>
    </el-dialog>
  </div>
</template>

<script setup lang="ts">
import { ref, reactive, computed, onMounted, watch } from 'vue'
import { useRoute } from 'vue-router'
import { getAlerts, getAlertDetail, updateAlertStatus, exportAlerts, batchUpdateAlertStatus, getAlertGroups, getGroupMembers } from '@/api/alert'
import { triggerForensics } from '@/api/asset'
import {
  parseAlertEvent, extractEventFacts, extractForensicsFindings, extractBaselineDiff,
  threatProfile, threatLabel, truncate, FINDING_MAX, DIFF_MAX,
  type AlertEvent,
} from '@/utils/alertEvidence'
import { 
  Refresh, ArrowDown, Check, Select, Warning, 
  WarningFilled, MoreFilled, Document, Aim, Download
} from '@element-plus/icons-vue'
import { ElMessageBox, ElNotification } from 'element-plus'
import { notify } from '@/components/feedback/toastStore'
import FilterBar, { type FilterField } from '@/components/common/FilterBar.vue'

const route = useRoute()

const alerts = ref<any[]>([])
const total = ref(0)
const page = ref(1)
const pageSize = ref(20)
const loading = ref(false)
const exporting = ref(false)
/** 批量操作选中的告警 id。勾选是页面级状态，跨页保留（el-table 的 reserve-selection） */
const selectedIds = ref<string[]>([])
/** 视图模式：list = 按条明细，group = 按事件归并 */
const viewMode = ref<'list' | 'group'>('list')
const groups = ref<any[]>([])
const dialogVisible = ref(false)
const currentAlert = ref<any>(null)
const detailLoading = ref(false)
const triggering = ref(false)

/*
  ===================== 事件详情（归并行的展开） =====================

  归并视图回答"这个问题出现了多少次"，但只有次数没有明细，用户点进去看到的
  是"一条代表告警" —— 数字写 193、详情里 1 条，对不上账，就会判定归并是假的。
  所以归并行必须能展开成「这个事件的每一次发生」。
*/
const eventDialogVisible = ref(false)
/** 当前打开的事件（归并行的原样数据，用于顶部汇总） */
const currentEvent = ref<any>(null)
/** 该事件下的全部明细告警（分页） */
const eventMembers = ref<any[]>([])
const eventTotal = ref(0)
const eventPage = ref(1)
const eventPageSize = ref(10)
const eventLoading = ref(false)
/**
 * 打开事件时冻结的筛选条件。
 *
 * 不能在翻页时重新 buildParams()：用户可能在事件详情开着的时候修改了背后的
 * 筛选框（虽然概率低），那样翻到第 2 页就换了口径，条数会飘。
 * 冻结一份快照，保证这次事件详情从第 1 页翻到最后一页都是同一个集合。
 */
const eventParams = ref<Record<string, any>>({})

/** 解析逻辑集中在 utils/alertEvidence，这里只负责取值；eventData 已解包 */
const alertEvent = computed<AlertEvent | null>(() => parseAlertEvent(currentAlert.value?.rawEvent))
const threatType = computed(() => String(currentAlert.value?.threatType || ''))

/** 「威胁是什么 + 判定依据」，全部来自事件真实字段 */
const profile = computed(() => threatProfile(threatType.value, alertEvent.value))

/** 原始事件保留原信封结构，供调试查阅 */
const rawJson = computed(() => {
  const raw = currentAlert.value?.rawEvent
  if (!raw) return ''
  if (typeof raw === 'string') {
    try {
      return JSON.stringify(JSON.parse(raw), null, 2)
    } catch {
      return raw
    }
  }
  try {
    return JSON.stringify(raw, null, 2)
  } catch {
    return String(raw)
  }
})

const eventFacts = computed(() => extractEventFacts(alertEvent.value, threatType.value))

const diffAll = computed(() => extractBaselineDiff(alertEvent.value?.data || null))
const diffRows = computed(() => diffAll.value.rows)
const diffStat = computed(() => ({
  added: diffAll.value.added, removed: diffAll.value.removed, modified: diffAll.value.modified,
}))
const diffTotal = computed(() => diffRows.value.length)
const diffHasNote = computed(() => diffRows.value.some(r => !!r.note))

/** 脚本块等内容型证据：超过 400 字符就不在字段表里挤，单独开一块 */
const payloadLabel = computed(() =>
  threatType.value === 'FILELESS' ? '命中的 PowerShell 脚本片段（Agent 截取上报，非完整脚本）' : '详细内容（节选）',
)
const payloadText = computed(() => {
  const d = alertEvent.value?.data || {}
  const text = typeof d.cmd === 'string' ? d.cmd : typeof d.details === 'string' ? d.details : ''
  return text.length > 400 ? truncate(text, 600) : ''
})

const findingsAll = computed(() => extractForensicsFindings(alertEvent.value?.data || null))
const findings = computed(() => findingsAll.value.slice(0, FINDING_MAX))
const findingsTotal = computed(() => findingsAll.value.length)
const findingsTruncated = computed(() => findingsTotal.value > FINDING_MAX)

function showDetail(row: any) {
  currentAlert.value = row
  dialogVisible.value = true
  // 列表接口为了体积可能不带 rawEvent，打开时补一次详情
  detailLoading.value = true
  getAlertDetail(row.id)
    .then((res: any) => {
      if (res?.code === 200 && res.data) currentAlert.value = res.data
    })
    .catch(() => { /* 失败则沿用列表行数据 */ })
    .finally(() => { detailLoading.value = false })
}

/** 下发 INTRUSION_SCAN 指令，报告随后可在「资产详情 → 入侵排查」查看 */
async function handleForensics() {
  const agentId = currentAlert.value?.agentId
  if (!agentId) {
    notify.warning('该告警缺少终端标识', '无法下发取证指令')
    return
  }
  triggering.value = true
  try {
    const res: any = await triggerForensics(agentId)
    if (res?.code === 200) {
      ElNotification({
        title: '取证指令已下发',
        message: `终端 ${agentId} 将执行深度排查，通常 30–60 秒完成，报告在「资产管理 → 该终端 → 入侵排查」查看。`,
        type: 'success',
        duration: 8000,
      })
      dialogVisible.value = false
    }
  } catch {
    /* 错误提示由请求拦截器统一处理 */
  } finally {
    triggering.value = false
  }
}

const filters = reactive({
  keyword: '',
  level: '',
  status: '',
  threatType: '',
  ipAddress: '',
  unit: '',
  responsiblePerson: '',
})

/**
 * 时间范围。
 * FilterBar 用 timeValue（一个 key→区间 的字典）承载日期控件，
 * 这里只有一个时间条件，所以字典里只有 startTime 一项。
 * 保留 timeRange 这个 computed 是因为导出、buildParams、chips 都按"单区间"语义在用它。
 */
const timeValue = ref<Record<string, [string, string] | null>>({ startTime: null })
const timeRange = computed<[string, string] | null>(() => timeValue.value.startTime ?? null)

/** 状态下拉里的 IGNORED 也必须列出来：否则误报忽略后无法回查，等于数据失踪 */
const THREAT_TYPES = [
  { label: '可疑 PowerShell 脚本块', value: 'FILELESS' },
  { label: '入侵痕迹', value: 'INTRUSION_TRACE' },
  { label: '基线偏差', value: 'BASELINE_VIOLATION' },
  { label: '可疑命令执行', value: 'SUSPICIOUS_COMMAND' },
  { label: '命中攻击特征', value: 'SIGNATURE_MATCH' },
  { label: '勒索行为', value: 'RANSOMWARE' },
  { label: '外设管控异常', value: 'USB_POLICY_FAILED' },
]

/**
 * 查询字段声明：覆盖本表全部要素（关键词 / 级别 / 状态 / 类型 / 终端 / 单位 / 责任人 / 时间）。
 *
 * display 用来把枚举还原成中文：条件回显里出现 "level：HIGH" 运维还得再翻译一次。
 */
/**
 * 查询条件。
 *
 * <h3>顺序即重要性</h3>
 * FilterBar 的规则是"按声明顺序取前 3 个进主行，其余收进「更多条件」"。
 * 所以这里把安全运营最常用的三个维度排在最前：威胁级别 → 处理状态 → 发现时间。
 * 「多严重、处理到哪一步、哪个时间窗」是值班人员每天开盘要回答的三个问题；
 * 而告警类型、终端、单位、责任人属于"已经知道要找什么"时才用的收窄条件。
 *
 * <p>若把时间留在最后，主行就会变成「级别 + 状态 + 告警类型」——
 * 类型有 10 来个枚举，扫读成本比时间窗高得多，不适合放在每天要看几十次的位置。
 */
const filterFields: FilterField[] = [
  { key: 'keyword', label: '关键词', placeholder: '标题 / 描述 / 终端 / IP', width: 200 },
  {
    key: 'level',
    label: '威胁级别',
    type: 'select',
    width: 120,
    placeholder: '所有级别',
    options: [
      { label: '严重', value: 'CRITICAL' },
      { label: '高危', value: 'HIGH' },
      { label: '中危', value: 'MEDIUM' },
      { label: '低危', value: 'LOW' },
    ],
    display: (v: any) => levelLabel(String(v)),
  },
  {
    key: 'status',
    label: '处理状态',
    type: 'select',
    width: 130,
    placeholder: '所有状态',
    options: [
      { label: '待处理', value: 'NEW' },
      { label: '进行中', value: 'ACKNOWLEDGED' },
      { label: '已闭环', value: 'RESOLVED' },
      { label: '已忽略', value: 'IGNORED' },
    ],
    display: (v: any) => statusLabel(String(v)),
  },
  { key: 'startTime', label: '发现时间', type: 'datetimerange' },
  {
    key: 'threatType',
    label: '告警类型',
    type: 'select',
    width: 170,
    placeholder: '所有类型',
    options: THREAT_TYPES,
    display: (v: any) => THREAT_TYPES.find(t => t.value === v)?.label || String(v),
  },
  { key: 'ipAddress', label: '受影响终端', placeholder: 'IP 或网段', width: 150 },
  { key: 'unit', label: '所属单位', placeholder: '任一级单位名称', width: 160 },
  { key: 'responsiblePerson', label: '责任人', placeholder: '搜索责任人', width: 130 },
]

/**
 * 时间快捷项、条件回显、清空单个条件这三件事都由 FilterBar 内置，
 * 这里不再重复实现：改造前本页自己写了一份 TIME_SHORTCUTS + activeChips + clearChip，
 * 与资产页、基线页各写一套。applied 快照也随之删掉——组件只在点查询后才更新回显，
 * 天然满足"回显必须与结果一致"的要求。
 */

/**
 * 从 URL 上取初始筛选条件。
 *
 * <h3>为什么必须有这一步</h3>
 * 通知中心里点一条「某终端高危告警」，跳的是 `/alerts?keyword=AGENT-xxx`。
 * 但本页此前从不读 `route.query`——于是"点了通知想去看那条告警"的实际结果是
 * 跳到告警列表第一页、筛选条件全空。用户看到的是一整张他没筛过的表，
 * 要么自己再去翻二十页，要么以为通知里的内容不存在。
 * 「点了能落到那条东西上」是通知可用的前提，比样式重要。
 *
 * <p>只认 `keyword`：这是后端 NotificationService 唯一会拼进 route 的参数。
 * 其余筛选条件（level/status/…）不在此处解析，避免出现"URL 里写了但没人读"的
 * 假接口——需要时再按同样方式扩展。
 */
function applyQueryFilters() {
  const kw = route.query.keyword
  if (typeof kw === 'string' && kw.trim()) {
    filters.keyword = kw.trim()
    return true
  }
  return false
}

onMounted(() => {
  const fromQuery = applyQueryFilters()
  loadData()
  if (fromQuery) {
    // 从通知点进来：说明一下"这张表是被筛过的"，否则用户会以为系统只剩这几条
    notify.info(
      `已按「${filters.keyword}」筛选`,
      '这是从通知点进来时带入的条件，点「重置」可看全部告警',
      'alert-deeplink'
    )
  }
})

/**
 * 同一页面内再点另一条通知：组件不会重新 mount，只变 query。
 * 不监听的话第二次点击看起来就是"没反应"。
 */
watch(
  () => route.query.keyword,
  (kw) => {
    const next = typeof kw === 'string' ? kw.trim() : ''
    if (!next || next === filters.keyword) return
    filters.keyword = next
    page.value = 1
    loadData()
  }
)

/** 点"查询"：回到第一页再取数，否则在第 5 页筛选后可能落在空页 */
function search() {
  page.value = 1
  loadData()
}

/**
 * 组装筛选参数。
 *
 * 抽成独立函数是因为导出也要用同一份条件：如果导出自己再拼一遍，
 * 早晚会出现"列表按 A 条件、导出按 B 条件"的错位，而用户会以为导出的是当前视图。
 */
function buildParams(includePaging = true) {
  const params: Record<string, any> = includePaging
    ? { page: page.value, size: pageSize.value }
    : {}
  for (const [k, v] of Object.entries(filters)) {
    if (typeof v === 'string' && v.trim()) params[k] = v.trim()
  }
  if (timeRange.value && timeRange.value.length === 2) {
    params.startTime = timeRange.value[0]
    params.endTime = timeRange.value[1]
  }
  return params
}

async function loadData() {
  loading.value = true
  const params = buildParams()

  // 两个视图共用同一套筛选参数：切视图时看到的必须是同一批数据的不同聚合
  if (viewMode.value === 'group') {
    try {
      const res = await getAlertGroups(params)
      groups.value = res.data?.records || []
      total.value = res.data?.total || 0
    } catch { /* empty */ } finally {
      loading.value = false
    }
    return
  }

  try {
    const res = await getAlerts(params)
    alerts.value = res.data?.records || []
    total.value = res.data?.total || 0
  } catch { /* empty */ } finally {
    loading.value = false
  }
}

/** 切视图：清掉勾选（归并视图不提供批量操作，留着勾选会让人以为还能批）并回第一页 */
function onViewChange() {
  clearSelection()
  page.value = 1
  loadData()
}

/**
 * 打开「事件详情」：该事件下的全部明细。
 *
 * <h3>为什么不再直接打开一条代表告警</h3>
 * 原实现是 {@code getAlertDetail(sampleId)} —— 打开组内 MIN(id) 那条。
 * 于是列表显示"出现 193 次"，点进去只有 1 条完整情报，用户看不到其余 192 次。
 * 「归并」在用户眼里就等于"把 193 条藏起来只给我看 1 条"。
 *
 * <h3>为什么先取汇总再取明细</h3>
 * 汇总（次数/首末时间/活跃天数）来自归并行本身，已经是准的，先开弹窗、
 * 顶部立即有内容，明细列表再加载——避免点一下之后整屏空白等接口。
 */
async function showEventDetail(row: any) {
  if (!row?.agentId || !row?.threatType || !row?.title) {
    notify.error('事件标识不完整', '缺少终端、类型或标题，无法定位明细')
    return
  }
  currentEvent.value = row
  eventMembers.value = []
  eventTotal.value = 0
  eventPage.value = 1
  // 冻结当前筛选条件，翻页时复用同一份（见 eventParams 注释）
  const { page: _p, size: _s, ...rest } = buildParams(false)
  eventParams.value = rest
  eventDialogVisible.value = true
  await loadEventMembers()
}

/** 取当前事件某一页的明细。条件 = 打开时的筛选快照 + 三元归并键 */
async function loadEventMembers() {
  const ev = currentEvent.value
  if (!ev) return
  eventLoading.value = true
  try {
    const res: any = await getGroupMembers({
      ...eventParams.value,
      agentId: ev.agentId,
      threatType: ev.threatType,
      title: ev.title,
      page: eventPage.value,
      size: eventPageSize.value,
    })
    eventMembers.value = res.data?.records || []
    eventTotal.value = res.data?.total || 0
  } catch {
    // 拦截器已提示
  } finally {
    eventLoading.value = false
  }
}

/** 从事件明细里再点开某一条的完整情报：叠在事件详情之上，关闭后回到明细列表 */
function openMemberDetail(row: any) {
  eventDialogVisible.value = false
  showDetail(row)
}

function fmtTime(v: string) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 19)
}

/*
  发现时间拆成日期 / 时刻两个字段，供表格两行展示。
  单行串「2026-12-26T15:03:02」实测 121px 宽，而两行最宽的一行只有 66px，
  所以列宽可以从 180 收到 110，把 70px 让给「威胁事件名称」——
  那张表 9 列合计一度 1314px，塞进 1058px 的容器里，
  默认滚动位置（scrollLeft=0）时固定右列会直接盖住时间列。
*/
function fmtDate(v: string) {
  if (!v) return '—'
  return String(v).replace('T', ' ').slice(0, 10)
}

function fmtClock(v: string) {
  if (!v) return ''
  return String(v).replace('T', ' ').slice(11, 19)
}

/**
 * 导出当前筛选结果。
 *
 * 后端异常时返回的是 JSON 而不是文件流，必须先判 content-type，
 * 否则会把一段错误信息存成 .csv 文件——用户打不开还以为是编码问题。
 */
async function exportCsv() {
  exporting.value = true
  const key = notify.progress('正在导出告警台账…', '导出完成后可直接在浏览器下载列表中取用')
  try {
    const res: any = await exportAlerts(buildParams(false))
    const contentType = res.headers?.['content-type'] || ''

    if (contentType.includes('application/json')) {
      const text = await (res.data as Blob).text()
      const err = JSON.parse(text || '{}')
      notify.settle(key, 'error', err.message || '导出失败')
      return
    }

    const blob = new Blob([res.data], { type: 'text/csv;charset=utf-8' })
    const url = URL.createObjectURL(blob)
    const link = document.createElement('a')
    link.href = url
    link.download = `alert-ledger-${new Date().toISOString().slice(0, 10)}.csv`
    document.body.appendChild(link)
    link.click()
    link.remove()
    URL.revokeObjectURL(url)
    notify.settle(key, 'success', '告警台账已导出')
  } catch (e: any) {
    notify.settle(key, 'error', '导出失败', e?.message || '网络异常')
  } finally {
    exporting.value = false
  }
}

function onSelectionChange(rows: any[]) {
  selectedIds.value = rows.map(r => r.id)
}

function clearSelection() {
  selectedIds.value = []
}

/**
 * 批量改状态。
 *
 * 必须把 skipped 告诉用户：越权或不存在的 id 会被后端静默跳过，
 * 只说"操作成功"会让用户以为 100 条全改了。
 *
 * <p><b>「误报忽略」要事前确认，其余两种不用。</b>
 * 判据不是"哪个更严重"，而是"错了之后怎么回来"：
 * 「标记已确认」「标记已解决」错了可以再点一次改回去，成本一次点击；
 * 而忽略是把告警从待处理队列里整体抹掉——它恰恰是唯一一个
 * "批量做完之后你再也看不见这批告警"的操作，逐条翻回去的成本
 * 和误点一次的成本完全不对等。这种不对称才需要拦住。
 * <p>不做事后 Undo：忽略 200 条之后逐条撤回不现实，
 * 给出一个点了也撤不干净的撤销按钮，比确认框更糟。
 */
async function batchStatus(status: string) {
  if (!selectedIds.value.length) return
  const label = statusLabel(status)

  if (status === 'IGNORED') {
    const n = selectedIds.value.length
    try {
      await ElMessageBox.confirm(
        `把这 ${n} 条告警标记为「误报忽略」？` +
        '忽略后它们会从待处理列表中移除，只能到「已忽略」筛选下逐条找回。',
        '批量忽略',
        {
          confirmButtonText: `忽略 ${n} 条`,
          cancelButtonText: '取消',
          type: 'warning',
          customClass: 'elite-message-box',
        }
      )
    } catch {
      // 用户取消：ElMessageBox 以 reject 表达取消，不该弹错误
      return
    }
  }

  try {
    const res = await batchUpdateAlertStatus({
      ids: selectedIds.value,
      status,
      // 与单条 updateAlertStatus 取值方式保持一致，避免两处置业人记录口径不同
      operator: localStorage.getItem('username') || '',
    })
    const updated = res.data?.updated ?? 0
    const skipped = res.data?.skipped ?? 0
    if (skipped > 0) {
      notify.warning(`${label} ${updated} 条，${skipped} 条跳过`, '跳过的记录无权修改或已不存在', 'alert-batch')
    } else {
      notify.success(`已将 ${updated} 条告警标记为${label}`, undefined, 'alert-batch')
    }
    clearSelection()
    loadData()
  } catch {
    // 拦截器已提示（含越权/参数错误的具体原因）
  }
}

function resetFilters() {
  filters.keyword = ''
  filters.level = ''
  filters.status = ''
  filters.threatType = ''
  filters.ipAddress = ''
  filters.unit = ''
  filters.responsiblePerson = ''
  // timeRange 是只读 computed，清空要写它背后的 timeValue
  timeValue.value = { startTime: null }
  page.value = 1
  loadData()
}

async function handleAlert(id: string, status: string) {
  try {
    await updateAlertStatus(id, { status, operator: localStorage.getItem('username') || '' })
    notify.success('状态已更新', undefined, 'alert-status')
    loadData()
  } catch { /* error handled by interceptor */ }
}

function levelLabel(level: string) {
  const map: Record<string, string> = { CRITICAL: '严重', HIGH: '高危', MEDIUM: '中危', LOW: '低危' }
  return map[level] || level
}

function statusTagType(status: string) {
  const map: Record<string, string> = { NEW: 'danger', ACKNOWLEDGED: 'warning', RESOLVED: 'success', IGNORED: 'info' }
  return map[status] || 'info'
}

function statusLabel(status: string) {
  const map: Record<string, string> = { NEW: '待处理', ACKNOWLEDGED: '分析中', RESOLVED: '已闭环', IGNORED: '已忽略' }
  return map[status] || status
}

/** 端点列只留短 ID，完整 agentId 放 tooltip */
function shortAgentId(agentId?: string) {
  if (!agentId) return '—'
  return agentId.length > 16 ? agentId.slice(0, 16) + '…' : agentId
}

/**
 * 组织全路径：一级 / 二级 / 三级 / 四级，去掉空段。
 * 后端四列独立存储，任一级都可能为空（小单位只登记到一级），
 * 直接拼会出现 "集团 /  / 财务部" 这种空档，必须过滤。
 */
function unitPath(row: any) {
  const parts = [row.unitLevel1, row.unitLevel2, row.unitLevel3, row.unitLevel4]
    .map((v: string) => (v || '').trim())
    .filter(Boolean)
  return parts.length ? parts.join(' / ') : '未登记'
}
</script>

<style scoped>
/* 受影响终端：IP 为主，主机名/短 ID 为辅 */
.endpoint-cell {
  display: flex;
  flex-direction: column;
  gap: 2px;
  line-height: 1.3;
}
.endpoint-ip {
  font-family: 'JetBrains Mono', 'Consolas', monospace;
  font-size: 13px;
  font-weight: 600;
  color: #0F172A;
}
.endpoint-host {
  font-size: 11px;
  color: #94A3B8;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.page-header-elite {
  padding: 32px;
}

.header-main {
  display: flex;
  justify-content: space-between;
  align-items: flex-start;
  margin-bottom: 24px;
}

.subtitle-elite {
  margin: 8px 0 0 0;
  color: var(--text-muted);
  font-size: 14px;
}

/* 查询条相关的样式（宽度、间距、回显胶囊、日期底色）全部由 FilterBar 统一提供，
   本页不再各写一份。改造前这里有 elite-filter-form / filter-kw / elite-date-range /
   active-filters / active-label / active-chip 六段局部样式，与资产页、基线页互不一致。 */

.border-header {
  padding: 24px 32px;
  border-bottom: 1px solid var(--card-border);
}

.header-labels {
  display: flex;
  justify-content: space-between;
  align-items: center;
  /* gap + wrap：批量栏出现时标题与操作区在同一行挤不下会自动换行，
     而不是把批量按钮压扁或溢出卡片 */
  gap: 12px;
  flex-wrap: wrap;
}

/* 批量操作栏：随勾选出现，用浅色底与表格区分开，避免误以为是表格的一部分 */
.batch-bar {
  display: flex;
  align-items: center;
  gap: 8px;
  padding: 6px 12px;
  background: var(--bg-pale);
  border-radius: 10px;
  flex-wrap: wrap;
}

.batch-count {
  font-size: 12px;
  color: var(--text-muted);
  white-space: nowrap;
}

/* 视图切换：与标题同一行，靠右对齐 */
.view-switch {
  margin-left: auto;
}

/* 出现次数徽标：这个视图的核心信息，用对比色让它一眼可见 */
.occur-badge {
  display: inline-block;
  min-width: 34px;
  padding: 2px 8px;
  border-radius: 10px;
  background: var(--warning-pale, var(--bg-pale));
  color: var(--warning, inherit);
  font-weight: 600;
  font-size: 12px;
}

/* 有待处理时着色，全处理完则保持常态——避免整列都是红色导致看不出重点 */
.pending-warn {
  color: var(--danger, inherit);
  font-weight: 600;
}

/* 时间列等宽：多个时间并排时对齐才便于扫读 */
.time-mono {
  font-variant-numeric: tabular-nums;
  font-size: 12px;
}

/* ===================== 事件详情 ===================== */

/*
  弹窗正文限高。
  内容总高约 950px（头部 100 + 汇总 180 + 明细表 380 + 分页 60），
  而 1366×768 的笔记本视口只有 ~700px 可用。不限高的话弹窗会超出屏幕，
  底部分页看不见，用户以为"只有这 10 条"。
  限高后由正文自己滚动：事件头与汇总始终在视野内，明细在内部滚。

  260 = 弹窗 header/footer 内边距（约 130px）+ top 偏移留白（约 130px）。
  取 260 而不是 220，是因为 220 时弹窗底部仍会超出 900px 视口约 28px，
  "差一点点被切掉"比明显超出去更难受——用户不知道该不该滚。
*/
.event-dialog-body {
  max-height: calc(100vh - 260px);
  overflow-y: auto;
  /* 滚动条不要压住内容 */
  padding-right: 4px;
}

/*
  汇总条：进入事件详情第一眼要回答"这个事件有多严重、发生了几次、还在不在发生"。
  用等分网格而不是描述列表：描述列表把标签放左边，6 项会拉成很长一列，
  数字被挤到右边不齐，扫读时要左右来回跳。
  数字在上、标签在下，纵向对齐成一排，眼睛只需平移一次。
*/
.event-summary {
  display: grid;
  grid-template-columns: repeat(3, minmax(0, 1fr));
  gap: 12px;
}

.summary-cell {
  display: flex;
  flex-direction: column;
  gap: 4px;
  padding: 14px 16px;
  background: var(--bg-pale);
  border-radius: 12px;
  min-width: 0;
}

/* 时间这类长文本需要更多横向空间，给 1.4 份 */
.summary-cell.wide {
  grid-column: span 1;
}

.summary-num {
  font-size: 20px;
  font-weight: 800;
  line-height: 1.15;
  color: var(--text-primary);
  font-variant-numeric: tabular-nums;
  /* 时间字符串比纯数字长，允许在极端窄屏下缩字号而不是溢出 */
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.summary-label {
  font-size: 12px;
  color: var(--text-muted);
}

/* 条数与汇总不一致的提示：常驻显示，不给 tooltip 才看得到的弱化处理 —— 
   数字对不上是用户最先怀疑"系统坏了"的地方，必须直接说 */
.sum-diff {
  font-size: 12px;
  color: var(--warning, #B45309);
  background: var(--warning-pale, #FFFBEB);
  padding: 2px 8px;
  border-radius: 10px;
  cursor: help;
}

.event-member-table {
  margin-top: 10px;
}

.member-desc {
  font-size: 12.5px;
  color: var(--text-primary);
}

/* 弹窗内的分页去掉外层 32px 大内边距，否则会把表格挤窄 */
.pagination-container.in-dialog {
  padding: 14px 0 0 0;
}

.count-badge {
  font-size: 12px;
  color: var(--text-muted);
  font-weight: 600;
  background: var(--bg-pale);
  padding: 4px 12px;
  border-radius: 20px;
}

.table-wrapper-elite {
  padding: 0 16px;
}

/*
  窄屏保护：9 列的最小宽度加起来约 1010px。
  视口 ≥1366 时容器够宽，各列按 min-width 等比拉伸，一张表刚好铺满，不需要滚动。
  但 1280 的笔记本（容器只有 924px）装不下，El-Table 会把 min-width 列继续压缩，
  导致「高危」被挤成竖排两字、IP 被折成 192.168.43.10 / 2 —— 比滚动难看得多。
  这里给表格一个硬下限：装不下时宁可横向滚动（勾选框与操作列都已 fixed），
  也不许把单元格压成竖排。
*/
.table-wrapper-elite :deep(.el-table__body),
.table-wrapper-elite :deep(.el-table__header) {
  min-width: 1010px;
}

.event-title-cell {
  display: flex;
  flex-direction: column;
}

/*
  标题可点：整块是"查看详情"的入口。
  悬停时标题变 accent 色 + 出现下划线，让人知道这里能点；
  光标改成手型，否则鼠标停在文字上没有任何反馈。
*/
.event-title-cell.is-clickable {
  cursor: pointer;
}

.event-title-cell.is-clickable:hover .event-title-text {
  color: var(--tone-indigo);
  text-decoration: underline;
  text-underline-offset: 2px;
}

/*
  详情按钮：有文字，才有人知道它是详情。
  用 text 变体而不是带边框的按钮：这一列固定在最右侧，加边框会吃掉宽度，
  把「发现时间」挤出可视区（宽度从 120 涨到 150 时就这样挤过一次）。
  文字 + 图标已经足够表达"可点"，不需要再加一圈框。
*/
.detail-btn {
  border-radius: 8px;
  padding: 0 6px;
  height: 24px;
  font-size: 12.5px;
}

/* 时间两行：日期在上、时刻在下，等宽数字让整列左沿对齐 */
.time-cell {
  display: flex;
  flex-direction: column;
  line-height: 16px;
}

/* 单位路径折行显示，不在中间断词 */
.unit-cell {
  display: block;
  line-height: 16px;
  word-break: break-word;
}

.time-date {
  font-size: 12.5px;
  font-variant-numeric: tabular-nums;
  color: var(--text-primary);
}

.time-clock {
  font-size: 11.5px;
  font-variant-numeric: tabular-nums;
  color: var(--text-muted);
}

.event-title-text {
  font-weight: 700;
  color: var(--text-primary);
  /* 与列上的 show-overflow-tooltip 配合：单行省略，保证每行等高 */
  display: block;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.event-id-sub {
  display: flex;
  align-items: center;
  gap: 6px;
  /* 必须禁止换行：中文标签 + 英文枚举在窄列里会折成两行，把行高撑成 3 行高，
     列表看着松散且不易扫读。枚举放不下就省略，它只是辅助标识。 */
  flex-wrap: nowrap;
  min-width: 0;
  font-size: 12px;
  color: var(--text-muted);
  font-family: monospace;
  margin-top: 3px;
}

.type-tag {
  flex: 0 0 auto;
  font-family: inherit;
  font-weight: 600;
}

.type-raw {
  flex: 0 1 auto;
  min-width: 0;
  font-size: 11px;
  opacity: .55;
  overflow: hidden;
  text-overflow: ellipsis;
  white-space: nowrap;
}

.severity-pill {
  display: inline-flex;
  align-items: center;
  gap: 8px;
  padding: 6px 14px;
  border-radius: 20px;
  font-size: 12px;
  font-weight: 700;
}

.severity-indicator {
  width: 6px;
  height: 6px;
  border-radius: 50%;
}

.severity-pill.critical { background: #FEF2F2; color: #DC2626; }
.severity-pill.critical .severity-indicator { background: #DC2626; box-shadow: 0 0 8px rgba(220, 38, 38, 0.5); }

.severity-pill.high { background: #FFF7ED; color: #EA580C; }
.severity-pill.high .severity-indicator { background: #EA580C; }

.severity-pill.medium { background: #EFF6FF; color: #2563EB; }
.severity-pill.medium .severity-indicator { background: #2563EB; }

.severity-pill.low { background: #F8FAFC; color: #64748B; }
.severity-pill.low .severity-indicator { background: #64748B; }

.severity-pill.mini { padding: 4px 10px; font-size: 11px; }

.action-icons {
  display: flex;
  justify-content: center;
  align-items: center;
}

.table-ops {
  display: flex;
  align-items: center;
}

.op-btn { font-weight: 700; font-size: 13px; }

.pagination-container {
  padding: 24px 32px;
  display: flex;
  justify-content: flex-end;
}

.elite-detail-content {
  padding: 8px 0;
}

.detail-hero {
  display: flex;
  align-items: center;
  gap: 20px;
  padding: 24px;
  border-radius: 16px;
  margin-bottom: 24px;
}

.detail-hero.critical { background: linear-gradient(135deg, #FEF2F2, #FEE2E2); color: #991B1B; }
.detail-hero.high { background: linear-gradient(135deg, #FFF7ED, #FFEDD5); color: #9A3412; }
.detail-hero.medium { background: linear-gradient(135deg, #EFF6FF, #DBEAFE); color: #1E40AF; }

.hero-info h4 { margin: 0; font-size: 18px; font-weight: 800; }
.hero-info p { margin: 4px 0 0 0; opacity: 0.8; font-size: 13px; }

.description-box {
  background: var(--bg-pale);
  padding: 16px;
  border-radius: 12px;
  font-size: 13px;
  line-height: 1.6;
  color: var(--text-primary);
}

:deep(.elite-descriptions .el-descriptions__label) {
  color: var(--text-muted);
  font-weight: 600;
}

:deep(.elite-descriptions .el-descriptions__content) {
  color: var(--text-primary);
  font-weight: 700;
}

/* ---------- 证据明细 ---------- */
.evidence-block {
  border: 1px solid var(--card-border);
  border-radius: 14px;
  padding: 16px;
  background: var(--bg-pale);
}

.evidence-title {
  display: flex;
  align-items: center;
  gap: 8px;
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
  margin-bottom: 12px;
}

.evidence-title .el-icon {
  color: var(--primary-color, #4f46e5);
}

.evidence-empty {
  font-size: 13px;
  color: var(--text-muted);
  line-height: 1.6;
  padding: 8px 0;
}

.evidence-section {
  margin-bottom: 12px;
}

.evidence-section-title {
  font-size: 12px;
  font-weight: 600;
  color: var(--text-muted);
  letter-spacing: .3px;
  margin-bottom: 8px;
}

.finding-item {
  display: flex;
  gap: 10px;
  align-items: flex-start;
  padding: 8px 10px;
  margin-bottom: 6px;
  background: #fff;
  border-radius: 10px;
  font-size: 13px;
}

.finding-dim {
  flex-shrink: 0;
  padding: 1px 8px;
  border-radius: 6px;
  background: #fef3c7;
  color: #b45309;
  font-size: 12px;
  white-space: nowrap;
}

.finding-body {
  min-width: 0;
}

.finding-name {
  color: var(--text-primary);
  font-weight: 600;
  word-break: break-all;
  line-height: 1.5;
}

.finding-desc {
  color: var(--text-muted);
  font-size: 12px;
  margin-top: 2px;
  word-break: break-all;
}

.evidence-more {
  font-size: 12px;
  color: var(--text-muted);
  padding: 4px 2px;
}

/* ---------- 威胁是什么 + 判定依据 ---------- */
.threat-block {
  background: var(--bg-pale);
  border: 1px solid var(--card-border);
  border-left: 3px solid var(--primary-color, #4f46e5);
  border-radius: 12px;
  padding: 14px 16px;
}

.threat-what {
  font-size: 14px;
  font-weight: 600;
  color: var(--text-primary);
  line-height: 1.65;
}

.basis-list {
  margin: 10px 0 0;
  padding: 0;
  list-style: none;
}

.basis-list li {
  display: flex;
  gap: 8px;
  font-size: 12.5px;
  color: var(--text-muted);
  line-height: 1.6;
  margin-bottom: 4px;
}

.basis-dot {
  flex-shrink: 0;
  width: 5px;
  height: 5px;
  border-radius: 50%;
  background: var(--primary-color, #4f46e5);
  margin-top: 7px;
}

/* ---------- 基线偏差差异表 ---------- */
.diff-summary {
  display: flex;
  align-items: center;
  gap: 8px;
  flex-wrap: wrap;
  margin-bottom: 10px;
}

.diff-chip {
  font-size: 12px;
  font-weight: 600;
  padding: 2px 10px;
  border-radius: 999px;
}

.diff-chip.added { background: #FEF2F2; color: #B91C1C; }
.diff-chip.removed { background: #F1F5F9; color: #475569; }
.diff-chip.modified { background: #FFFBEB; color: #B45309; }

.diff-hint {
  font-size: 11.5px;
  color: var(--text-muted);
}

.diff-table {
  background: #fff;
  border-radius: 10px;
  overflow: hidden;
}

:deep(.diff-table .el-table__cell) {
  padding: 5px 0;
}

.mono {
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
}

.payload-text {
  margin: 0;
  padding: 12px 14px;
  background: #0F172A;
  color: #E2E8F0;
  border-radius: 10px;
  font-family: ui-monospace, SFMono-Regular, Menlo, Consolas, monospace;
  font-size: 12px;
  line-height: 1.6;
  white-space: pre-wrap;
  word-break: break-all;
}

.fact-table {
  background: #fff;
  border-radius: 10px;
  overflow: hidden;
}

.fact-value {
  word-break: break-all;
  font-family: 'JetBrains Mono', Consolas, monospace;
  font-size: 12px;
}

:deep(.raw-collapse .el-collapse-item__header) {
  font-size: 13px;
  font-weight: 600;
  color: var(--text-muted);
  background: transparent;
}

:deep(.raw-collapse .el-collapse-item__wrap) {
  background: transparent;
}

.raw-json {
  margin: 0;
  max-height: 240px;
  overflow: auto;
  background: #0f172a;
  color: #e2e8f0;
  padding: 12px;
  border-radius: 10px;
  font-size: 12px;
  line-height: 1.6;
  font-family: 'JetBrains Mono', Consolas, monospace;
  white-space: pre-wrap;
  word-break: break-all;
}
</style>
