#!/usr/bin/env node
/**
 * 通过 CDP 驱动一个已开调试口的 Chrome，对线上 XDR 做真实浏览器端到端验证：
 *   登录 → 探针下载（票据直链，看浏览器是否立即接管）→ 令牌自动续期 → 逐页巡检
 *
 * 为什么不用 chrome://inspect 的开关：Chrome 158 该开关只暴露受限通道，
 * /json/* 全 404、WS 不回应，标准 CDP 客户端连不上。需另起一个带
 * --remote-debugging-port 的实例（独立 user-data-dir，不动日常浏览器）。
 *
 * 用法：
 *   XDR_USER=admin XDR_PASSWORD=*** XDR_CDP=http://127.0.0.1:9333 node scripts/web_e2e.mjs [baseUrl]
 */
import fs from 'node:fs'
import path from 'node:path'
import os from 'node:os'

const BASE = (process.argv[2] || 'http://111.229.201.185').replace(/\/$/, '')
const CDP = process.env.XDR_CDP || 'http://127.0.0.1:9333'
const USER = process.env.XDR_USER || 'admin'
const PASS = process.env.XDR_PASSWORD || ''
const DOWNLOAD_DIR = path.join(os.homedir(), 'xdr-chrome-test', 'Downloads')

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))
const results = []
const record = (name, ok, detail) => {
  results.push({ name, ok, detail })
  console.log(`${ok ? 'PASS' : 'FAIL'}  ${name}${detail ? '  — ' + detail : ''}`)
}

class Session {
  constructor(ws) {
    this.ws = ws
    this.id = 0
    this.pending = new Map()
    this.handlers = []
    ws.addEventListener('message', (e) => {
      const m = JSON.parse(e.data)
      if (m.id && this.pending.has(m.id)) {
        const { resolve, reject } = this.pending.get(m.id)
        this.pending.delete(m.id)
        m.error ? reject(new Error(m.error.message)) : resolve(m.result)
      } else if (m.method) {
        this.handlers.forEach((f) => f(m))
      }
    })
  }
  on(f) { this.handlers.push(f) }
  send(method, params = {}, sessionId) {
    const id = ++this.id
    const payload = sessionId ? { id, method, params, sessionId } : { id, method, params }
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify(payload))
      setTimeout(() => {
        if (this.pending.has(id)) { this.pending.delete(id); reject(new Error('超时: ' + method)) }
      }, 90000)
    })
  }
}

async function main() {
  const ver = await (await fetch(CDP + '/json/version')).json()
  const ws = new WebSocket(ver.webSocketDebuggerUrl)
  await new Promise((res, rej) => {
    ws.addEventListener('open', res, { once: true })
    ws.addEventListener('error', () => rej(new Error('CDP 连接失败')), { once: true })
  })
  const cdp = new Session(ws)

  const errors = []
  const httpErrs = []
  const reqs = []
  const downloads = []
  cdp.on((m) => {
    const p = m.params || {}
    if (m.method === 'Runtime.exceptionThrown') errors.push('异常: ' + (p.exceptionDetails?.exception?.description || p.exceptionDetails?.text || '').slice(0, 160))
    if (m.method === 'Runtime.consoleAPICalled' && p.type === 'error') errors.push('console: ' + (p.args || []).map((a) => a.value ?? a.description ?? '').join(' ').slice(0, 160))
    if (m.method === 'Log.entryAdded' && p.entry?.level === 'error') errors.push('log: ' + p.entry.text.slice(0, 160))
    if (m.method === 'Network.responseReceived' && p.response.status >= 400) httpErrs.push(`${p.response.status} ${p.response.url.slice(0, 110)}`)
    if (m.method === 'Network.requestWillBeSent') reqs.push(p.request.url)
    if (m.method === 'Browser.downloadWillBegin') downloads.push({ state: 'start', suggestedFilename: p.suggestedFilename })
    if (m.method === 'Browser.downloadProgress') downloads.push({ state: p.state, received: p.receivedBytes, total: p.totalBytes })
  })

  fs.mkdirSync(DOWNLOAD_DIR, { recursive: true })
  for (const f of fs.readdirSync(DOWNLOAD_DIR)) fs.rmSync(path.join(DOWNLOAD_DIR, f), { force: true })
  await cdp.send('Browser.setDownloadBehavior', { behavior: 'allow', downloadPath: DOWNLOAD_DIR, eventsEnabled: true })

  // 复用用户窗口里的标签页，不另开
  const targets = (await cdp.send('Target.getTargets')).targetInfos.filter((t) => t.type === 'page' && t.url.includes(BASE))
  const targetId = targets[0]?.targetId || (await cdp.send('Target.createTarget', { url: 'about:blank' })).targetId
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true })
  const S = (m, p) => cdp.send(m, p, sessionId)
  await S('Page.enable'); await S('Runtime.enable'); await S('Log.enable'); await S('Network.enable')

  const evalJs = async (expr) => {
    const r = await S('Runtime.evaluate', { expression: expr, awaitPromise: true, returnByValue: true })
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.exception?.description || r.exceptionDetails.text)
    return r.result.value
  }
  const goto = async (url, wait = 3500) => { await S('Page.navigate', { url }); await sleep(wait) }
  const waitFor = async (expr, timeout = 20000, step = 400) => {
    const end = Date.now() + timeout
    while (Date.now() < end) {
      try { if (await evalJs(expr)) return true } catch {}
      await sleep(step)
    }
    return false
  }

  console.log(`\n站点 ${BASE}  ·  调试口 ${CDP}\n`)

  // 1. 登录页
  await goto(`${BASE}/login`, 4000)
  record('打开登录页', true, await evalJs(`JSON.stringify({ url: location.href, inputs: document.querySelectorAll('input').length })`))

  await evalJs(`(() => { localStorage.clear(); return true })()`)
  await S('Page.reload')
  await sleep(3500)

  // 2. 登录
  await evalJs(`(() => {
    const set = (sel, val) => {
      const el = document.querySelector(sel); if (!el) return false;
      Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set.call(el, val);
      el.dispatchEvent(new Event('input', { bubbles: true }));
      el.dispatchEvent(new Event('change', { bubbles: true }));
      return true;
    };
    return set('input[placeholder*="用户名"]', ${JSON.stringify(USER)}) && set('input[type="password"]', ${JSON.stringify(PASS)});
  })()`)
  await sleep(300)
  // 登录页按钮文案是「安全登入系统」，不是「登录」，匹配要宽一点
  const clicked = await evalJs(`(() => { const b=[...document.querySelectorAll('button')].find(x=>/登\\s*[录入]/.test(x.textContent)); if(!b) return false; b.click(); return true })()`)
  record('点击登录', !!clicked)
  const ok = await waitFor(`location.pathname !== '/login' && !!localStorage.getItem('accessToken')`, 25000)
  record('登录成功', ok, await evalJs(`JSON.stringify({ path: location.pathname, atLen: (localStorage.getItem('accessToken')||'').length, rtLen: (localStorage.getItem('refreshToken')||'').length })`))

  // 3. 下载
  await goto(`${BASE}/download`, 4000)
  record('打开下载中心', true, await evalJs(`JSON.stringify({ path: location.pathname, btns: [...document.querySelectorAll('button')].map(b=>b.textContent.trim()).filter(Boolean) })`))

  const before = reqs.length
  const t0 = Date.now()
  await evalJs(`(() => { const b=[...document.querySelectorAll('button')].find(x=>/立即下载/.test(x.textContent)); if(!b) return false; b.click(); return true })()`)
  await sleep(1500)
  const started = downloads.find((d) => d.state === 'start')
  record('点击后浏览器立即接管下载', !!started, started ? `${started.suggestedFilename}，${Date.now() - t0}ms 内开始` : '1.5s 内未见下载事件')
  record('票据接口被调用', reqs.slice(before).some((u) => u.includes('/ticket')), reqs.slice(before).find((u) => u.includes('/ticket')) || '未捕获')

  let file = null
  const deadline = Date.now() + 180000
  let last = -1, stable = 0
  while (Date.now() < deadline) {
    const files = fs.readdirSync(DOWNLOAD_DIR)
    const tmp = files.find((f) => f.endsWith('.crdownload'))
    const done = files.filter((f) => !f.endsWith('.crdownload'))
    if (done.length && !tmp) {
      const p = path.join(DOWNLOAD_DIR, done[0])
      const size = fs.statSync(p).size
      if (size === last) stable++; else { stable = 0; last = size }
      if (stable >= 2) { file = { name: done[0], size, head: fs.readFileSync(p).subarray(0, 4).toString('hex') }; break }
    }
    await sleep(800)
  }
  record('文件完整落盘', !!file && file.head === '504b0304' && file.size > 20000000, file ? `${file.name} ${file.size} 字节 zip=${file.head === '504b0304'}` : '超时: ' + JSON.stringify(fs.readdirSync(DOWNLOAD_DIR)))

  const progress = downloads.filter((d) => d.state === 'inProgress')
  if (progress.length) {
    const max = progress.reduce((a, b) => (b.received > a.received ? b : a))
    record('下载有进度事件', true, `${progress.length} 次，最大 ${max.received}/${max.total} 字节`)
  } else {
    record('下载有进度事件', false, '未收到 downloadProgress')
  }

  const toast = await evalJs(`(document.body.innerText.match(/已开始下载[^\\n]*|下载失败[^\\n]*/)||[])[0] || '无提示'`)
  record('页面提示文案', /已开始下载/.test(toast), toast)

  // 4. 令牌自动续期
  await evalJs(`(() => { localStorage.setItem('accessToken','invalid.token.value'); return true })()`)
  await goto(`${BASE}/assets`, 2500)
  const renewed = await waitFor(`(() => { const t = localStorage.getItem('accessToken')||''; return t.length > 60 && t !== 'invalid.token.value' })()`, 20000)
  record('令牌失效后自动续期', !!renewed && (await evalJs(`location.pathname !== '/login'`)), await evalJs(`JSON.stringify({ path: location.pathname, atLen: (localStorage.getItem('accessToken')||'').length })`))

  // 5. 逐页巡检
  const pages = [['dashboard', '仪表盘'], ['assets', '资产'], ['alerts', '告警'], ['baselines', '基线'], ['compliance', '合规'], ['policy', '策略'], ['upgrade', '升级'], ['download', '下载'], ['users', '用户']]
  for (const [route, label] of pages) {
    const eb = errors.length, hb = httpErrs.length
    await goto(`${BASE}/${route}`, 3500)
    const info = JSON.parse(await evalJs(`JSON.stringify({ path: location.pathname, len: document.body.innerText.trim().length })`))
    const nh = httpErrs.slice(hb)
    record(`页面 ${label}`, info.path.startsWith('/' + route) && info.len > 50 && nh.length === 0, `${info.len}字 报错${errors.length - eb} 接口异常${nh.length}${nh.length ? ' → ' + nh.join(' , ') : ''}`)
  }

  console.log('\n=== 前端报错汇总 ===')
  console.log(errors.length ? JSON.stringify([...new Set(errors)].slice(0, 8), null, 1) : '无')
  console.log('=== HTTP >=400 ===')
  console.log(httpErrs.length ? JSON.stringify([...new Set(httpErrs)].slice(0, 8), null, 1) : '无')

  const bad = results.filter((r) => !r.ok)
  console.log(`\n=== ${results.length - bad.length}/${results.length} 通过 ===`)
  bad.forEach((b) => console.log('  失败:', b.name, '|', b.detail))
  process.exit(bad.length ? 1 : 0)
}

main().catch((e) => { console.error('运行失败:', e.message); process.exit(2) })
