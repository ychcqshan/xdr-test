/**
 * 网页功能巡检（真实 Chromium + CDP，零依赖）
 *
 * 用本机已安装的 Chromium 打开线上站点，登录后逐页访问，
 * 收集：接口 4xx/5xx、控制台 error、未捕获异常、页面空白、下载结果。
 *
 * 用法：node scripts/web_probe.mjs [baseUrl]
 */
import { spawn } from 'node:child_process'
import fs from 'node:fs'
import path from 'node:path'
import os from 'node:os'

const CHROME = process.env.CHROME_PATH ||
  'C:/Users/secred/AppData/Local/ms-playwright/chromium-1223/chrome-win64/chrome.exe'
const BASE = (process.argv[2] || process.env.BASE_URL || 'http://111.229.201.185').replace(/\/$/, '')
const PORT = 9333
const OUT = path.resolve('.tmp-deploy')
const SHOTS = path.join(OUT, 'shots')
const USER = process.env.XDR_USER || 'admin'
const PASS = process.env.XDR_PASSWORD || 'admin123'

const PAGES = [
  ['看板', '/dashboard'],
  ['资产台账', '/assets'],
  ['告警中心', '/alerts'],
  ['基线管理', '/baselines'],
  ['合规检查', '/compliance'],
  ['策略管理', '/policy'],
  ['升级管理', '/upgrade'],
  ['用户管理', '/users'],
  ['下载中心', '/download'],
]

const sleep = (ms) => new Promise((r) => setTimeout(r, ms))

class CDP {
  constructor(url) {
    this.url = url
    this.id = 0
    this.pending = new Map()
    this.listeners = []
  }
  connect() {
    return new Promise((resolve, reject) => {
      this.ws = new WebSocket(this.url)
      this.ws.addEventListener('open', () => resolve())
      this.ws.addEventListener('error', (e) => reject(new Error('ws error: ' + e.message)))
      this.ws.addEventListener('message', (ev) => {
        const msg = JSON.parse(ev.data)
        if (msg.id && this.pending.has(msg.id)) {
          const { resolve: res, reject: rej } = this.pending.get(msg.id)
          this.pending.delete(msg.id)
          msg.error ? rej(new Error(msg.error.message)) : res(msg.result)
        } else if (msg.method) {
          for (const fn of this.listeners) fn(msg)
        }
      })
    })
  }
  on(fn) { this.listeners.push(fn) }
  send(method, params = {}, sessionId) {
    const id = ++this.id
    const payload = { id, method, params }
    if (sessionId) payload.sessionId = sessionId
    return new Promise((resolve, reject) => {
      this.pending.set(id, { resolve, reject })
      this.ws.send(JSON.stringify(payload))
      setTimeout(() => {
        if (this.pending.has(id)) {
          this.pending.delete(id)
          reject(new Error(`timeout: ${method}`))
        }
      }, 30000)
    })
  }
}

async function launch() {
  const profile = path.join(os.tmpdir(), 'xdr-probe-profile')
  const proc = spawn(CHROME, [
    '--headless=new', `--remote-debugging-port=${PORT}`,
    '--no-proxy-server', '--disable-background-networking',
    `--user-data-dir=${profile}`, '--no-first-run', '--no-default-browser-check',
    '--disable-gpu', '--disable-dev-shm-usage', '--window-size=1440,900', 'about:blank',
  ], { stdio: 'ignore', detached: false })

  for (let i = 0; i < 60; i++) {
    try {
      const r = await fetch(`http://127.0.0.1:${PORT}/json/version`)
      const v = await r.json()
      return { proc, wsUrl: v.webSocketDebuggerUrl }
    } catch { await sleep(250) }
  }
  throw new Error('Chromium 启动失败')
}

async function main() {
  fs.mkdirSync(SHOTS, { recursive: true })
  const { proc, wsUrl } = await launch()
  const cdp = new CDP(wsUrl)
  await cdp.connect()

  const downloadDir = path.join(OUT, 'downloads')
  fs.rmSync(downloadDir, { recursive: true, force: true })
  fs.mkdirSync(downloadDir, { recursive: true })
  await cdp.send('Browser.setDownloadBehavior', { behavior: 'allow', downloadPath: downloadDir })

  const { targetId } = await cdp.send('Target.createTarget', { url: 'about:blank' })
  const { sessionId } = await cdp.send('Target.attachToTarget', { targetId, flatten: true })

  let netErrors = []
  let consoleErrors = []
  let exceptions = []
  let downloads = []

  cdp.on((msg) => {
    if (msg.sessionId !== sessionId) return
    if (msg.method === 'Network.responseReceived') {
      const { response, type } = msg.params
      if (response.status >= 400) {
        netErrors.push({ status: response.status, url: response.url.replace(BASE, ''), type })
      }
    }
    if (msg.method === 'Runtime.consoleAPICalled' && msg.params.type === 'error') {
      consoleErrors.push(msg.params.args.map((a) => a.value ?? a.description ?? '').join(' ').slice(0, 300))
    }
    if (msg.method === 'Runtime.exceptionThrown') {
      exceptions.push((msg.params.exceptionDetails.exception?.description || '').slice(0, 300))
    }
    if (msg.method === 'Page.downloadWillBegin') {
      downloads.push({ name: msg.params.suggestedFilename, state: 'begin' })
    }
    if (msg.method === 'Page.downloadProgress') {
      const d = downloads[downloads.length - 1]
      if (d) { d.state = msg.params.state; d.received = msg.params.receivedBytes; d.total = msg.params.totalBytes }
    }
  })

  await cdp.send('Page.enable', {}, sessionId)
  await cdp.send('Runtime.enable', {}, sessionId)
  await cdp.send('Network.enable', {}, sessionId)

  const evalJs = async (expression) => {
    const r = await cdp.send('Runtime.evaluate', {
      expression, returnByValue: true, awaitPromise: true,
    }, sessionId)
    if (r.exceptionDetails) throw new Error(r.exceptionDetails.text)
    return r.result.value
  }

  const goto = async (url, wait = 2500) => {
    await cdp.send('Page.navigate', { url }, sessionId)
    await sleep(wait)
  }

  // ---------- 1. 登录 ----------
  console.log(`\n[1] 打开 ${BASE}/login`)
  await goto(`${BASE}/login`, 3000)
  const loginInfo = await evalJs(`(() => ({
    href: location.href,
    title: document.title,
    htmlLen: document.documentElement.innerHTML.length,
    inputs: document.querySelectorAll('input').length,
    buttons: [...document.querySelectorAll('button')].map(b => b.textContent.trim()).slice(0, 5)
  }))()`)
  console.log('    页面：', JSON.stringify(loginInfo))

  await evalJs(`(() => {
    const set = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, 'value').set;
    const [u, p] = document.querySelectorAll('input');
    set.call(u, ${JSON.stringify(USER)}); u.dispatchEvent(new Event('input', { bubbles: true }));
    set.call(p, ${JSON.stringify(PASS)}); p.dispatchEvent(new Event('input', { bubbles: true }));
    return true;
  })()`)
  await sleep(300)
  await evalJs(`(() => {
    const btn = [...document.querySelectorAll('button')].find(b => /登\\s*录/.test(b.textContent));
    if (btn) btn.click();
    return !!btn;
  })()`)
  await sleep(3500)
  const afterLogin = await evalJs(`({ url: location.pathname, token: !!localStorage.getItem('accessToken') })`)
  console.log('    登录后：', JSON.stringify(afterLogin))
  const loginOk = afterLogin.token && !afterLogin.url.includes('/login')
  if (!loginOk) {
    const tip = await evalJs(`document.body.innerText.slice(0, 300)`)
    console.log('    [X] 登录失败：', tip.replace(/\n/g, ' | '))
  }

  const loginErrors = netErrors.length
  const report = { base: BASE, time: new Date().toISOString(), login: loginOk, pages: [] }

  // ---------- 2. 逐页巡检 ----------
  console.log('\n[2] 逐页访问')
  for (const [name, route] of PAGES) {
    const before = { net: netErrors.length, con: consoleErrors.length, exc: exceptions.length }
    await goto(`${BASE}${route}`, route === '/download' ? 2500 : 3000)

    const info = await evalJs(`(() => {
      const body = document.body.innerText || '';
      const cards = document.querySelectorAll('.el-card, .el-table__row, .stat-card').length;
      const loadErr = body.includes('加载失败') || body.includes('请求失败') || body.includes('网络错误');
      return {
        path: location.pathname,
        title: document.title,
        textLen: body.length,
        nodes: cards,
        hasLoading: !!document.querySelector('.el-loading-mask'),
        loadErr,
        snippet: body.replace(/\\s+/g, ' ').slice(0, 80)
      };
    })()`)

    const newNet = netErrors.slice(before.net)
    const newCon = consoleErrors.slice(before.con)
    const newExc = exceptions.slice(before.exc)
    const blank = info.textLen < 120
    const ok = info.path === route && !blank && !info.loadErr && newNet.length === 0 && newExc.length === 0

    console.log(`  ${ok ? '[OK]' : '[X] '} ${name.padEnd(6, '　')} ${info.path.padEnd(12)} 文本${String(info.textLen).padStart(5)} 组件${String(info.nodes).padStart(3)}` +
      (newNet.length ? `  接口异常${newNet.length}` : '') +
      (newExc.length ? `  JS异常${newExc.length}` : '') +
      (info.loadErr ? '  页面报错' : '') + (blank ? '  空白' : ''))

    for (const e of newNet) console.log(`        ↳ HTTP ${e.status} ${e.url}`)
    for (const e of newExc) console.log(`        ↳ ${e.split('\n')[0]}`)
    for (const e of newCon) console.log(`        ↳ console: ${e}`)

    await cdp.send('Page.captureScreenshot', { format: 'png' }, sessionId).then(({ data }) => {
      fs.writeFileSync(path.join(SHOTS, `${route.replace(/\//g, '_') || 'root'}.png`), Buffer.from(data, 'base64'))
    }).catch(() => {})

    report.pages.push({ name, route, ok, info, netErrors: newNet, exceptions: newExc, consoleErrors: newCon })
  }

  // ---------- 3. 告警详情弹窗（证据明细） ----------
  console.log('\n[3] 告警详情弹窗')
  await goto(`${BASE}/alerts`, 3000)
  const dialog = await evalJs(`(async () => {
    const row = document.querySelector('.el-table__row');
    if (!row) return { ok: false, msg: '无告警数据' };
    const btn = [...row.querySelectorAll('button')].find(b => /详情/.test(b.textContent))
      || row.querySelector('button');
    if (!btn) return { ok: false, msg: '无详情按钮' };
    btn.click();
    await new Promise(r => setTimeout(r, 1800));
    const dlg = document.querySelector('.el-dialog');
    const text = dlg ? dlg.innerText.replace(/\\s+/g, ' ').slice(0, 200) : '';
    const hasEvidence = !!dlg && text.includes('证据');
    const btns = dlg ? [...dlg.querySelectorAll('button')].map(b => b.textContent.trim()).filter(Boolean) : [];
    return { ok: !!dlg, hasEvidence, btns, text };
  })()`)
  console.log('    ', JSON.stringify(dialog).slice(0, 300))
  report.alertDialog = dialog
  await cdp.send('Page.captureScreenshot', { format: 'png' }, sessionId).then(({ data }) => {
    fs.writeFileSync(path.join(SHOTS, '_alert_dialog.png'), Buffer.from(data, 'base64'))
  }).catch(() => {})

  // ---------- 4. 探针下载 ----------
  console.log('\n[4] 探针下载（Windows）')
  downloads = []
  await goto(`${BASE}/download`, 2500)
  const dlStart = Date.now()
  await evalJs(`(() => {
    const btn = [...document.querySelectorAll('button')].find(b => /立即下载/.test(b.textContent));
    if (btn) btn.click();
    return !!btn;
  })()`)
  let toast = ''
  for (let i = 0; i < 40; i++) {
    await sleep(500)
    toast = await evalJs(`(() => {
      const m = document.querySelector('.el-message');
      return m ? m.innerText.trim() : '';
    })()`)
    if (toast) break
  }
  await sleep(3000)
  const files = fs.existsSync(downloadDir)
    ? fs.readdirSync(downloadDir).map((f) => ({ f, size: fs.statSync(path.join(downloadDir, f)).size }))
    : []
  console.log(`    提示文案: ${toast || '(无)'}`)
  console.log(`    下载事件: ${JSON.stringify(downloads)}`)
  console.log(`    落盘文件: ${JSON.stringify(files)}`)
  report.download = { toast, events: downloads, files, costMs: Date.now() - dlStart }

  // 下载接口的真实响应
  const apiInfo = await evalJs(`(async () => {
    const token = localStorage.getItem('accessToken');
    const r = await fetch('/api/v1/upgrades/agent/windows', { headers: { Authorization: 'Bearer ' + token } });
    const ct = r.headers.get('content-type') || '';
    if (ct.includes('json')) {
      return { status: r.status, contentType: ct, body: (await r.text()).slice(0, 300) };
    }
    const b = await r.blob();
    return { status: r.status, contentType: ct, size: b.size };
  })()`)
  console.log('    接口直连:', JSON.stringify(apiInfo))
  report.downloadApi = apiInfo

  // ---------- 5. 汇总 ----------
  fs.writeFileSync(path.join(OUT, 'web_probe_result.json'), JSON.stringify(
    { ...report, allNetErrors: netErrors, allExceptions: exceptions }, null, 2))

  const failed = report.pages.filter((p) => !p.ok)
  console.log(`\n===== 巡检结果：${report.pages.length - failed.length}/${report.pages.length} 页正常 =====`)
  console.log(`      登录: ${loginOk ? '成功' : '失败'} ｜ 接口异常累计 ${netErrors.length} ｜ JS 异常 ${exceptions.length}`)
  if (failed.length) console.log('      异常页：' + failed.map((p) => p.name).join('、'))
  console.log(`      报告: ${path.join(OUT, 'web_probe_result.json')}`)
  console.log(`      截图: ${SHOTS}`)

  await cdp.send('Browser.close').catch(() => {})
  try { proc.kill() } catch {}
}

main().catch(async (e) => {
  console.error('[X] 巡检失败:', e.message)
  process.exit(1)
})
