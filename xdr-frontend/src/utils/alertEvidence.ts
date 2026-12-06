/**
 * 告警原始事件解析工具。
 *
 * 后端把 Agent 上报的 eventData 原样存进 alert.raw_event（JSON 字符串），结构随 type 变化：
 * - INTRUSION_TRACE：取证报告 {summary, persistence, processes, network, fileResidue, ...}
 * - 运行时告警：{type, severity, rule_name, cmd, process, user, mitre, timestamp}
 *
 * 详情弹窗需要把这些内容提炼成"证据"，否则用户只能看到一句固定描述。
 */

export type RawEvent = Record<string, any>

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

/** 列表展示上限，超出部分提示看原始 JSON */
export const FINDING_MAX = 30

/** 解析 rawEvent：兼容已反序列化对象与 JSON 字符串，失败返回 null 走降级文案 */
export function parseRawEvent(raw: unknown): RawEvent | null {
  if (!raw) return null
  if (typeof raw === 'object') return raw as RawEvent
  if (typeof raw !== 'string') return null
  try {
    const parsed = JSON.parse(raw)
    return parsed && typeof parsed === 'object' ? parsed : null
  } catch {
    return null
  }
}

/** 运行时告警里值得单独列出的字段 */
const FACT_LABELS: Record<string, string> = {
  type: '事件类型',
  rule_name: '命中规则',
  severity: '原始等级',
  cmd: '命令行',
  command: '命令行',
  commandLine: '命令行',
  message: '消息',
  process: '进程',
  processName: '进程名',
  user: '用户',
  username: '用户',
  mitre: 'MITRE 技术',
  timestamp: '事件时间',
  filePath: '文件路径',
  ip: '目标地址',
  remoteIp: '远端地址',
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

/**
 * 运行时告警的关键字段；取证报告（含 summary）走 extractForensicsFindings，避免重复罗列。
 */
export function extractEventFacts(obj: RawEvent | null): EventFact[] {
  if (!obj || obj.summary) return []
  const facts: EventFact[] = []
  for (const [key, label] of Object.entries(FACT_LABELS)) {
    const v = toText(obj[key])
    if (!v) continue
    // 同义字段只保留一条（如 cmd 与 command 都存在时）
    if (facts.some(f => f.label === label)) continue
    facts.push({ label, value: v })
  }
  return facts
}

const FORENSIC_DIMS = ['persistence', 'processes', 'network', 'fileResidue']

/**
 * 从取证报告里抽出判定为可疑的条目。
 * persistence 是字典套数组（Run/Services/Tasks…），其余维度是数组；
 * fileResidue 本身即残留物，全部计入。
 */
export function extractForensicsFindings(obj: RawEvent | null): Finding[] {
  if (!obj || !obj.summary) return []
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
    const v = obj[dim]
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
