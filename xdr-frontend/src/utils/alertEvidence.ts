/**
 * 告警证据解析工具。
 *
 * 后端把 Agent 上报的原始事件原样存进 alert.raw_event，外层是信封：
 *   { agentId, priority, eventType, eventData: { ... } }
 * 真正的事实都在 eventData 里，结构随 type 变化：
 * - BASELINE_VIOLATION：{ type: PROCESS|PORT|..., added: [], removed: [], modified: [] }
 * - FILELESS：{ event_id: 4104, cmd, message, module, action, severity, timestamp }
 * - INTRUSION_TRACE：取证报告 { summary, persistence, processes, network, fileResidue, ... }
 * - USB_POLICY_FAILED：{ mode, enabled, message }
 *
 * 这里只做「结构化提炼」，不臆造结论：判定依据全部来自事件里的真实字段。
 */

export type RawEvent = Record<string, any>

export interface AlertEvent {
  /** 信封字段：agentId / priority / eventType */
  meta: RawEvent
  /** 事实主体：eventData（没有信封时即原始对象） */
  data: RawEvent
}

export interface EventFact {
  label: string
  value: string
}

export interface Finding {
  /** 取证维度，如 persistence/Run、processes、network */
  dim: string
  /** 可疑对象（路径、进程名、IP、账户等） */
  name: string
  /** 判定依据 */
  desc: string
}

export interface ThreatProfile {
  /** 威胁类型的中文名 */
  label: string
  /** 一句话说清「这是什么威胁」 */
  what: string
  /** 判定依据，逐条来自事件字段 */
  basis: string[]
}

export type DiffKind = 'added' | 'removed' | 'modified'

export interface DiffRow {
  kind: DiffKind
  /** 条目名称；PROCESS 取 name，PORT 取 port，缺失时回落 '-' */
  name: string
  /** 路径 / 协议等定位信息 */
  path: string
  /** PID 等易变标识 */
  pid: string
  /** 变更前后的补充说明 */
  note: string
}

/** 列表展示上限，超出部分提示看原始 JSON */
export const FINDING_MAX = 30
/** 基线偏差表展示上限，避免 34 行直接铺满弹窗 */
export const DIFF_MAX = 40

/** 解析 rawEvent：兼容信封结构、已反序列化对象与 JSON 字符串 */
export function parseAlertEvent(raw: unknown): AlertEvent | null {
  if (!raw) return null
  let parsed: any = raw
  if (typeof raw === 'string') {
    try {
      parsed = JSON.parse(raw)
    } catch {
      return null
    }
  }
  if (!parsed || typeof parsed !== 'object') return null
  const data = parsed.eventData && typeof parsed.eventData === 'object' ? parsed.eventData : parsed
  const meta: RawEvent = {}
  for (const k of ['agentId', 'priority', 'eventType']) {
    if (parsed[k] !== undefined) meta[k] = parsed[k]
  }
  return { meta, data }
}

function toText(v: any): string {
  if (v === null || v === undefined) return ''
  if (typeof v === 'string') return v
  if (typeof v === 'number' || typeof v === 'boolean') return String(v)
  try {
    return JSON.stringify(v)
  } catch {
    return String(v)
  }
}

/** 取一个对象里第一个非空字段，用于适配各条目的不同命名 */
function pick(obj: RawEvent, keys: string[]): string {
  for (const k of keys) {
    const v = toText(obj[k])
    if (v) return v
  }
  return ''
}

const TYPE_LABELS: Record<string, string> = {
  PROCESS: '进程',
  PORT: '端口',
  SERVICE: '服务',
  ACCOUNT: '账户',
  SOFTWARE: '软件',
  REGISTRY: '注册表',
  USB: '外设',
}

const THREAT_LABELS: Record<string, string> = {
  BASELINE_VIOLATION: '基线偏差',
  FILELESS: '无文件攻击',
  INTRUSION_TRACE: '入侵痕迹',
  USB_POLICY_FAILED: '外设管控异常',
  MALWARE: '恶意程序',
  RANSOMWARE: '勒索行为',
  HONEYPOT: '诱饵触发',
}

/** Agent 回的处置动作，直接翻译；DETECTED 是真的没阻断，不能写成「已处置」 */
const ACTION_LABELS: Record<string, string> = {
  DETECTED: '仅检测告警，未阻断',
  BLOCKED: '已阻断',
  KILLED: '已终止进程',
  QUARANTINED: '已隔离',
}

export function threatLabel(type: string): string {
  return THREAT_LABELS[type] || type || '未知类型'
}

/** 运行时告警里值得单独列出的字段 */
const FACT_LABELS: Record<string, string> = {
  type: '事件类型',
  rule_name: '命中规则',
  ruleName: '命中规则',
  severity: '原始等级',
  cmd: '命令行',
  command: '命令行',
  commandLine: '命令行',
  message: '消息',
  process: '进程',
  processName: '进程名',
  user: '用户',
  username: '用户',
  account: '账户',
  mitre: 'MITRE 技术',
  timestamp: '事件时间',
  filePath: '文件路径',
  file_path: '文件路径',
  ip: '目标地址',
  remoteIp: '远端地址',
  action: '处置动作',
  module: '检测模块',
  event_id: '事件 ID',
  mode: '策略模式',
  enabled: '策略生效',
  pid: 'PID',
}

/**
 * 基线类事件不铺字段表（信息量在差异表里），取证报告走 findings，
 * 其余告警把关键字段直接列出来。
 */
export function extractEventFacts(event: AlertEvent | null, type = ''): EventFact[] {
  if (!event || event.data.summary || isBaseline(event.data)) return []
  const facts: EventFact[] = []
  for (const [key, label] of Object.entries(FACT_LABELS)) {
    const v = toText(event.data[key])
    if (!v) continue
    // 同义字段只保留一条（如 cmd 与 command 都存在时）
    if (facts.some(f => f.label === label)) continue
    // 命令行/脚本块太长，交给证据区单独展示
    if ((label === '命令行') && v.length > 400) continue
    facts.push({ label, value: v })
  }
  // 基线偏差的类型字段已在威胁描述里讲清楚，不再重复
  return type === 'BASELINE_VIOLATION' ? facts.filter(f => f.label !== '事件类型') : facts
}

function isBaseline(data: RawEvent): boolean {
  return Array.isArray(data.added) || Array.isArray(data.removed) || Array.isArray(data.modified)
}

const DIFF_KEYS: Record<string, string> = {
  PROCESS: 'name',
  SERVICE: 'name',
  ACCOUNT: 'name',
  SOFTWARE: 'name',
  PORT: 'port',
  REGISTRY: 'key',
}

/** 把 added/removed/modified 归一成可读的行；跳过只有 PID 没有名字的空条目噪声 */
export function extractBaselineDiff(data: RawEvent | null): { rows: DiffRow[]; added: number; removed: number; modified: number } {
  const out: DiffRow[] = []
  const stat = { added: 0, removed: 0, modified: 0 }
  if (!data) return { rows: out, ...stat }
  const primaryKey = DIFF_KEYS[toText(data.type).toUpperCase()] || 'name'

  const toRow = (kind: DiffKind, x: any): DiffRow => {
    const isModified = kind === 'modified'
    // 后端 modified 条目是 { baseline, current }；兼容 before/after、old/new 命名
    const before = isModified ? (x.baseline || x.before || x.old || {}) : x
    const after = isModified ? (x.current || x.after || x.new || {}) : x
    const base = { ...(before && typeof before === 'object' ? before : {}), ...(after && typeof after === 'object' ? after : {}) }
    const name = pick(base, [primaryKey, 'name', 'path', 'port', 'key', 'value'])
      || pick(x, ['name', 'port', 'key'])
    const path = pick(base, ['path', 'imagePath', 'protocol', 'key'])
    const pid = pick(base, ['pid'])
    let note = ''
    if (isModified) {
      const changed: string[] = []
      for (const k of Object.keys(base)) {
        const b = toText((before || {})[k])
        const a = toText((after || {})[k])
        if (b !== a && (b || a)) changed.push(`${k}: ${b || '空'} → ${a || '空'}`)
      }
      note = changed.join('；')
    }
    return { kind, name: name || '-', path, pid, note }
  }

  for (const kind of ['added', 'removed', 'modified'] as DiffKind[]) {
    const list = data[kind]
    if (!Array.isArray(list)) continue
    for (const x of list) {
      if (!x || typeof x !== 'object') continue
      // 进程快照里偶尔会出现只有 pid、没有名称和路径的空条目
      if (kind !== 'modified' && !pick(x, [primaryKey, 'name', 'path', 'port', 'key'])) continue
      stat[kind]++
      out.push(toRow(kind, x))
    }
  }
  return { rows: out, ...stat }
}

const FORENSIC_DIMS = ['persistence', 'processes', 'network', 'fileResidue']

/**
 * 从取证报告里抽出判定为可疑的条目。
 * persistence 是字典套数组（Run/Services/Tasks…），其余维度是数组；
 * fileResidue 本身即残留物，全部计入。
 */
export function extractForensicsFindings(data: RawEvent | null): Finding[] {
  if (!data || !data.summary) return []
  const all: Finding[] = []

  const add = (dim: string, x: any) => {
    if (!x || typeof x !== 'object') return
    const name = pick(x, ['name', 'path', 'imagePath', 'key', 'account', 'ip', 'cmd', 'command', 'process', 'host'])
    const desc = pick(x, ['reason', 'description', 'detail', 'evidence', 'cmd', 'command', 'value'])
    all.push({ dim, name: name || '-', desc })
  }

  const walkList = (dim: string, list: any[], forced: boolean) => {
    for (const x of list) {
      if (forced || x?.isSuspicious) add(dim, x)
    }
  }

  for (const dim of FORENSIC_DIMS) {
    const v = data[dim]
    const forced = dim === 'fileResidue'
    if (Array.isArray(v)) {
      walkList(dim, v, forced)
    } else if (v && typeof v === 'object') {
      for (const [sub, list] of Object.entries(v)) {
        if (Array.isArray(list)) walkList(`${dim}/${sub}`, list, forced)
      }
    }
  }
  return all
}

/** 长文本（PowerShell 脚本块等）截断，完整内容仍在原始 JSON 里 */
export function truncate(text: string, max = 600): string {
  if (!text) return ''
  return text.length > max ? `${text.slice(0, max)}…` : text
}

/**
 * 「威胁是什么 + 判定依据」。
 * 依据只陈述事件里真实存在的字段，缺少字段时宁可不写也不猜。
 */
export function threatProfile(type: string, event: AlertEvent | null): ThreatProfile {
  const label = threatLabel(type)
  const d = event?.data || {}

  if (type === 'BASELINE_VIOLATION') {
    const kind = toText(d.type).toUpperCase()
    const kindLabel = TYPE_LABELS[kind] || kind || '未知对象'
    const diff = extractBaselineDiff(d)
    const total = diff.added + diff.removed + diff.modified
    return {
      label,
      what: `${kindLabel}清单与基线版本不一致：新增 ${diff.added} 项、消失 ${diff.removed} 项${diff.modified ? `、变更 ${diff.modified} 项` : ''}，共 ${total} 项偏差。`,
      basis: [
        `比对口径：${kindLabel}类型基线逐项比对，基线清单里没有的记为「新增」，快照里没有的记为「消失」`,
        `事件来源：${toText(d.source) || '基线比对服务'}`,
        diff.added ? `新增 ${diff.added} 项需要确认：基线冻结后新出现的${kindLabel}，可能是软件安装、也可能是恶意驻留` : '',
        diff.removed ? `消失 ${diff.removed} 项一般是进程退出或服务停止；${kind === 'PROCESS' ? '进程的快照本来就随运行状态变化，' : ''}数量持续增长才值得追` : '',
      ].filter(Boolean),
    }
  }

  if (type === 'FILELESS') {
    const eid = toText(d.event_id)
    const action = toText(d.action)
    return {
      label,
      what: `终端上执行了一段被判定为可疑的 PowerShell 脚本块${eid ? `（Windows 事件 ${eid}）` : ''}，未落地可执行文件。`,
      basis: [
        eid ? `数据来源：Windows 事件日志 ${eid}（PowerShell 脚本块记录）` : '数据来源：PowerShell 脚本块记录',
        toText(d.message) ? `检测判定：${toText(d.message)}` : '',
        action ? `处置动作：${ACTION_LABELS[action.toUpperCase()] || action}` : '',
        toText(d.module) ? `检测模块：${toText(d.module)}` : '',
      ].filter(Boolean),
    }
  }

  if (type === 'INTRUSION_TRACE') {
    const s = d.summary || {}
    const found = toText(s.foundAnomalies)
    return {
      label,
      what: `深度取证扫描${found ? `发现 ${found} 项异常` : '完成'}，覆盖持久化、进程伪装、网络连接与文件残留四个维度。`,
      basis: [
        found ? `判定结果：${found} 项被标记为可疑（isSuspicious=true），下方证据只列这些条目` : '',
        toText(s.osType) || toText(s.osVersion) ? `扫描环境：${toText(s.osType)} ${toText(s.osVersion)}` : '',
        toText(s.scanDuration) ? `扫描耗时：${toText(s.scanDuration)}` : '',
        toText(s.riskScore) ? `综合风险分：${toText(s.riskScore)}` : '',
      ].filter(Boolean),
    }
  }

  if (type === 'USB_POLICY_FAILED') {
    return {
      label,
      what: `终端外设管控策略没有写进系统，当前处于未受控状态。`,
      basis: [
        toText(d.message) ? `失败原因：${toText(d.message)}` : '',
        toText(d.mode) ? `期望策略：${toText(d.mode)}` : '',
        d.enabled !== undefined ? `当前生效状态：${d.enabled ? '已生效' : '未生效'}` : '',
      ].filter(Boolean),
    }
  }

  const facts = extractEventFacts(event, type)
  return {
    label,
    what: toText(d.message) || toText(d.title) || `命中 ${label} 检测规则。`,
    basis: facts.slice(0, 4).map(f => `${f.label}：${f.value}`),
  }
}
