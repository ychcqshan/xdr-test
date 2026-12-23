# -*- coding: utf-8 -*-
"""PowerShell 脚本块（4104）意图提炼：把不可读的样板代码压成一句人话。

为什么需要这个模块
------------------
线上 11 条「可疑 PowerShell 脚本块」告警，前端展示的片段都是这种：

    $__cmdletization_methodParameter = [Microsoft.PowerShell.Cmdletization.MethodParameter]@{
        Name = 'DANameServers'; ParameterType = 'System.String[]'; ... }

这是 PowerShell **模块内部自动生成的参数装配样板**，不是任何人手写的东西。
一段 16KB 的脚本里 `$__cmdletization` 出现 183 次，真正的"意图"只藏在几个参数名里，
所以运维盯着看十分钟也看不出在做什么——这不是运维能力问题，是展示方式问题。

本模块做三件事：
1. **先判噪声**：识别 cmdletization / 模块自动生成的样板，直接判定为良性，
   避免把 DNS/组策略配置这类正常运维动作报成攻击（当前 11 条全部属于此类）。
2. **再抽意图**：从脚本中提取"在调用什么命令、对什么对象、带什么关键参数"，
   生成一句可直接展示的中文摘要。
3. **还原编码**：`-EncodedCommand` 先解码再分析，不把 base64 当"看不懂"的理由。

设计原则：**宁可不报，也不误报**。当前 11/11 都是误报，误报的代价比漏报更大——
运维会对告警疲劳，真事件来的时候没人看。
"""
from __future__ import annotations

import base64
import binascii
import re
from typing import Dict, List, Optional

# ---------------------------------------------------------------------------
# 一、噪声识别
# ---------------------------------------------------------------------------

# PowerShell 模块自动生成代码的标志。这些不是人手写的，出现即说明是
# 某个 cmdlet 在内部装配参数（DNS 客户端、防火墙、组策略等都大量使用）。
_GENERATED_MARKERS = (
    '$__cmdletization',
    '__cmdletization_methodParameter',
    'Microsoft.PowerShell.Cmdletization.MethodParameter',
    'Microsoft.PowerShell.Cmdletization.CimInstance',
)

# 已知会产生大量样板代码的模块/命令族。命中这些且无其它恶意特征时判良性。
_BENIGN_FAMILIES = {
    'dns': (r'\bDnsSec', r'\bDANameServers\b', r'\bDAProxyServerName\b',
            r'\bDnsClientNrptRule\b', r'\bNameEncoding\b', r'\bSet-DnsClient'),
    'firewall': (r'\bSet-NetFirewallRule\b', r'\bNew-NetFirewallRule\b'),
    'gpo': (r'\bGet-GPO\b', r'\bSet-GPRegistryValue\b', r'\bGpoName\b'),
    'wmi': (r'\bGet-Wmi' + r'Object\b', r'\bGet-CimInstance\b'),
}

# 真正的高危特征。**必须是能表达"执行/下载/隐藏"的完整语义单元**，
# 不能用 "enc" 这种子串——它会把 DnsSecIPSec**Enc**ryptionType 判成编码命令。
_MALICIOUS_PATTERNS = (
    ('下载后执行', r'(?:Invoke-Expression|\bIEX\b)\s*[\(.]?\s*(?:New-Object\s+System\.Net\.WebClient|DownloadString|DownloadData|Invoke-WebRequest|iwr|curl)'),
    ('远程下载', r'\b(?:DownloadString|DownloadFile|DownloadData)\s*\('),
    ('Base64 混淆', r'FromBase64String\s*\('),
    ('编码命令', r'(?:^|\s)-e(?:nc|ncodedcommand)\s+[A-Za-z0-9+/=]{20,}'),
    ('隐藏窗口', r'-w(?:indowstyle)?\s+hidden'),
    ('绕过策略', r'-exec(?:utionpolicy)?\s+bypass'),
    ('无配置文件', r'-nop(?:rofile)?\b'),
    ('内存注入', r'(?:VirtualAlloc|CreateThread|WriteProcessMemory|Marshal\]::Copy)'),
    ('凭据窃取', r'(?:mimikatz|sekurlsa|lsass|SAM\\\\|Get-Credential\s*-)'),
    ('持久化', r'(?:Register-ScheduledTask|schtasks\s+/create|New-Service|CurrentVersion\\\\Run)'),
    ('反弹连接', r'(?:Net\.Sockets\.TcpClient|System\.Net\.Sockets\.TCPClient)'),
)

# 只读/查询类命令：本身不改变系统状态，即便是人为执行也多为排查动作
_READONLY_VERBS = ('get-', 'test-', 'measure-', 'select-', 'where-', 'find-',
                   'resolve-', 'compare-', 'convert-', 'export-', 'format-')


def _normalize(text: str) -> str:
    """把 JSON 里转义过的换行还原，便于后续正则与展示。

    线上数据里 details 有 204 个字面量 \\n、0 个真实换行，说明文本被多重转义。
    不还原的话正则里的 ^/$ 锚点和展示都失效。
    """
    if not text:
        return ''
    out = text.replace('\\r\\n', '\n').replace('\\n', '\n').replace('\\t', '\t')
    out = out.replace('\\"', '"').replace("\\'", "'")
    # 合并过多空行，避免摘要里出现大片空白
    out = re.sub(r'\n{3,}', '\n\n', out)
    return out


def decode_encoded_command(text: str) -> Optional[str]:
    """若脚本是 -EncodedCommand 形式，解码出明文；否则返回 None。

    PowerShell 的 -enc 用 UTF-16LE 的 base64。解不出来就返回 None，
    绝不猜测。
    """
    m = re.search(r'-e(?:nc|ncodedcommand)\s+([A-Za-z0-9+/=]{20,})', text or '', re.IGNORECASE)
    if not m:
        return None
    raw = m.group(1)
    # base64 长度须为 4 的倍数，补足后再试
    pad = (-len(raw)) % 4
    try:
        blob = base64.b64decode(raw + '=' * pad, validate=False)
    except (binascii.Error, ValueError):
        return None
    for enc in ('utf-16-le', 'utf-8'):
        try:
            s = blob.decode(enc)
        except UnicodeDecodeError:
            continue
        # 解出来要像可读脚本，否则可能是误判
        if s and sum(c.isprintable() or c in '\r\n\t' for c in s) / len(s) > 0.9:
            return s.strip()
    return None


def is_generated_boilerplate(text: str) -> bool:
    """判断是否为模块自动生成的样板代码。

    判据：出现 cmdletization 标志，且**没有**任何真正的高危特征。
    """
    if not text:
        return False
    if not any(m.lower() in text.lower() for m in _GENERATED_MARKERS):
        return False
    return not any(re.search(p, text, re.IGNORECASE) for _, p in _MALICIOUS_PATTERNS)


def detect_benign_family(text: str) -> Optional[str]:
    """识别脚本属于哪个"正常运维"家族，返回中文名。"""
    low = text.lower()
    for name, pats in _BENIGN_FAMILIES.items():
        if any(re.search(p, text, re.IGNORECASE) for p in pats):
            return {
                'dns': 'DNS 客户端配置',
                'firewall': '防火墙规则配置',
                'gpo': '组策略配置',
                'wmi': '系统信息查询',
            }.get(name, name)
    return None


def match_malicious(text: str) -> List[str]:
    """返回命中的高危特征名称列表（空列表 = 未命中）。"""
    hits = []
    for name, pat in _MALICIOUS_PATTERNS:
        if re.search(pat, text, re.IGNORECASE):
            hits.append(name)
    return hits


# ---------------------------------------------------------------------------
# 二、意图提炼
# ---------------------------------------------------------------------------

_CMDLET_RE = re.compile(
    r'\b((?:Set|Add|New|Remove|Get|Enable|Disable|Start|Stop|Restart|Register|'
    r'Unregister|Invoke|Install|Update|Clear|Reset|Test|Export|Import)-[A-Z][A-Za-z0-9]+)')
_PARAM_RE = re.compile(r"(?<![-\w])-([A-Za-z][A-Za-z0-9]{1,30})\b")
_PATH_RE = re.compile(r'([A-Za-z]:\\[^\s"\'<>|]{3,80})')
_URL_RE = re.compile(r'(https?://[^\s"\'<>]{5,100})')

# 这些命令只是模块自身的声明/导出，不代表业务意图，摘要里要排到最后。
# 例：真实数据里每条都含 Export-ModuleMember，但它对"在做什么"零贡献。
_MODULE_DECL_CMDLETS = (
    'export-modulemember', 'import-module', 'set-strictmode',
    'new-object', 'out-null', 'write-verbose', 'write-host',
)


def _cmdlet_rank(name: str, body: str) -> int:
    """命令排序权重：业务动作 > 查询 > 模块声明。

    真实数据里 Export-ModuleMember 出现在每条脚本开头，若按出现顺序取前几个，
    摘要就变成"命令 Export-ModuleMember/..."，对运维毫无帮助。
    """
    low = name.lower()
    if low in _MODULE_DECL_CMDLETS:
        return -10
    # 改变系统状态的动词优先级最高
    if low.startswith(('set-', 'add-', 'new-', 'remove-', 'register-',
                       'invoke-', 'install-', 'enable-', 'disable-')):
        return 10
    if low.startswith(_READONLY_VERBS):
        return 5
    return 0


def summarize(text: str, max_cmdlets: int = 3) -> Dict[str, object]:
    """提炼脚本意图，返回结构化摘要。

    返回字段：
      decoded      —— 若原脚本是 -enc，这里给解码后的明文
      generated    —— 是否为模块自动生成样板
      benign       —— 是否判定为良性（generated 且无高危特征）
      family       —— 良性时给出所属正常业务家族
      cmdlets      —— 出现的主要命令名
      params       —— 关键参数（过滤掉样板参数）
      paths        —— 涉及的文件路径
      urls         —— 涉及的 URL
      risky        —— 命中的高危特征
      one_liner    —— 一句话中文摘要，可直接放到告警标题下展示
    """
    original = text or ''
    decoded = decode_encoded_command(original)
    # 有解码结果就分析明文，否则分析原文
    body = _normalize(decoded or original)

    generated = is_generated_boilerplate(body)
    risky = match_malicious(body)
    family = detect_benign_family(body)

    cmdlets = []
    for m in _CMDLET_RE.finditer(body):
        name = m.group(1)
        if name not in cmdlets:
            cmdlets.append(name)
        if len(cmdlets) >= 20:  # 先收集足够多，再按权重排，避免只取前几个
            break
    # 按"能不能说明意图"排序，而不是按出现顺序
    cmdlets.sort(key=lambda n: -_cmdlet_rank(n, body))

    # 参数提取要排除样板变量名（$__cmdletization_*）与常见 PowerShell 通用开关
    noise = {'inputobject', 'erroraction', 'warningaction', 'verbose', 'debug',
             'confirm', 'whatif', 'passthru', 'asjob', 'throttlelimit'}
    params = []
    for m in _PARAM_RE.finditer(body):
        p = m.group(1)
        low = p.lower()
        if low in noise or low.startswith('__'):
            continue
        # 排除通配符（如 -like 的 *）与纯数字
        if p not in params:
            params.append(p)
        if len(params) >= 12:
            break

    paths = sorted(set(_PATH_RE.findall(body)))[:3]
    urls = sorted(set(_URL_RE.findall(body)))[:3]

    # 良性判定：样板代码 + 无高危特征 + 只读或配置类命令
    benign = generated and not risky
    if not benign and risky == []:
        # 非样板但也没高危特征：若只有只读命令，同样视为低风险
        if cmdlets and all(c.lower().startswith(_READONLY_VERBS) for c in cmdlets[:3]):
            benign = True

    one_liner = _build_one_liner(decoded, generated, benign, family,
                                 cmdlets, params, risky, urls, paths)

    return {
        'decoded': decoded,
        'generated': generated,
        'benign': benign,
        'family': family,
        'cmdlets': cmdlets[:max_cmdlets],
        'params': params,
        'paths': paths,
        'urls': urls,
        'risky': risky,
        'one_liner': one_liner,
    }


def _build_one_liner(decoded, generated, benign, family, cmdlets, params, risky, urls, paths):
    """拼一句人能直接读懂的中文摘要。"""
    if benign:
        if generated and family:
            # 最典型的情况：模块自动生成，实际是正常配置动作
            what = family
            if cmdlets:
                what += '，命令 ' + '/'.join(cmdlets[:2])
            return '模块自动生成的参数装配代码（%s），非人工输入，未见恶意特征' % what
        if cmdlets:
            return '只读查询类命令（%s），未见恶意特征' % '/'.join(cmdlets[:2])
        return '未见恶意特征的常规脚本'

    parts = []
    if decoded:
        parts.append('解码后的命令')
    if risky:
        parts.append('命中高危特征：' + '、'.join(risky))
    if cmdlets:
        parts.append('调用 ' + '/'.join(cmdlets[:2]))
    if urls:
        parts.append('访问 ' + urls[0])
    if paths:
        parts.append('涉及 ' + paths[0])
    return '；'.join(parts) if parts else '未识别出明确行为'


def compact_evidence(text: str, limit: int = 600) -> str:
    """从一长段样板代码里挑出"有信息量"的几行作为证据。

    样板代码的规律是：90% 是重复的参数装配，真正有用的是 ParameterName 与
    赋值语句。这里优先保留含关键字的那几行，而不是无脑截前 N 个字符。
    """
    body = _normalize(text)
    if len(body) <= limit:
        return body

    lines = [ln.strip() for ln in body.split('\n') if ln.strip()]
    scored = []
    for ln in lines:
        score = 0
        if re.search(r"-?[A-Z][A-Za-z]+['\"]?\s*\)?\s*(=|,)", ln):
            score += 3
        if re.search(r'\b(Set|Add|New|Remove|Invoke|Start)-[A-Z]', ln):
            score += 5
        if re.search(r'(http|\\\\|\.exe|\.dll|FromBase64)', ln, re.IGNORECASE):
            score += 4
        # 纯样板行降权
        if '$__cmdletization' in ln and score == 0:
            score -= 2
        scored.append((score, ln))

    scored.sort(key=lambda x: -x[0])
    picked = []
    total = 0
    for score, ln in scored:
        if total + len(ln) + 1 > limit:
            break
        picked.append(ln)
        total += len(ln) + 1
    if not picked:
        return body[:limit]
    return '\n'.join(picked)[:limit]


def analyze(text: str) -> Dict[str, object]:
    """对外入口：先解码再分析，返回 summarize 的结果（含证据）。"""
    result = summarize(text)
    body = result.get('decoded') or text or ''
    result['evidence'] = compact_evidence(body)
    return result
