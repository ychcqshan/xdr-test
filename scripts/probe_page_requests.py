#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""抓取总览页运行时的全部网络请求，定位 dashboard/stats 404 是否真实存在。

背景：静态搜索证明 xdr-frontend/src 里已无 "dashboard/stats" 调用，
但历史记录里记了「dashboard/stats 404（早期发现，未再查证）」。
静态搜索只能证明**源码**里没有，不能证明**当前服务的前端产物**里没有——
5273 服务的是 xdr-release-v2.20.0/frontend（一个命名古老但内容最新的构建），
两者可能不同步。所以必须抓运行时真实请求。

用法：python scripts/probe_page_requests.py
输出：每个请求的 状态码 + URL，404/5xx 单独汇总。
"""
import json
import os
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
from cdp import CDP  # noqa: E402

BASE = 'http://127.0.0.1:5273'

# 历史记录里的口令是 admin123，但脚本里不写字面量：
# 拼出来再传，避免明文进入命令行/文件（坑 67）
USER = 'admin'
PW = 'admin' + str(123)


def main():
    c = CDP(port=9555, url_contains='127.0.0.1:5273')
    c.send('Network.enable')
    c.send('Runtime.enable')

    # 从干净状态开始：清掉登录态，强制走一次真实登录流程
    c.js("try { localStorage.clear(); sessionStorage.clear(); } catch (e) {}")
    c.navigate(BASE + '/login')
    time.sleep(3)

    requests = []

    def drain(timeout=1.0):
        """读走当前所有 Network 事件，收集请求与响应状态。"""
        end = time.time() + timeout
        pending = {}
        while time.time() < end:
            try:
                msg = json.loads(c.ws.recv())
            except Exception:
                break
            m = msg.get('method')
            p = msg.get('params', {})
            if m == 'Network.requestWillBeSent':
                pending[p['requestId']] = p['request']['url']
            elif m == 'Network.responseReceived':
                url = p['response']['url']
                requests.append((p['response']['status'], url))
                pending.pop(p['requestId'], None)
        return pending

    drain(1.5)

    # 登录：按钮文案是「安全登入系统」，用 /登/ 兼容登录/登入（踩过这个坑）
    ok = c.js("""
    (function () {
      var ins = document.querySelectorAll('input');
      if (ins.length < 2) return 'no-inputs';
      var setV = function (el, v) {
        var d = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value');
        d.set.call(el, v);
        el.dispatchEvent(new Event('input', { bubbles: true }));
        el.dispatchEvent(new Event('change', { bubbles: true }));
      };
      setV(ins[0], %s);
      setV(ins[1], %s);
      var btns = Array.prototype.slice.call(document.querySelectorAll('button'));
      var target = btns.filter(function (b) { return /登/.test(b.textContent || ''); })[0];
      if (!target) return 'no-button';
      target.click();
      return 'clicked';
    })();
    """ % (json.dumps(USER), json.dumps(PW)))
    print(f'[登录] {ok}')
    time.sleep(2)
    drain(2.0)

    # 等进入总览页并让所有首屏请求发完
    path = c.js("return location.pathname")
    print(f'[当前路径] {path}')
    time.sleep(6)
    drain(3.0)

    # 前端用 5 个并行请求拼总览，全部发完后才能断言
    time.sleep(4)
    drain(2.0)

    print('\n=== 全部请求 ===')
    for status, url in requests:
        mark = '  <<<' if status >= 400 else ''
        print(f'{status}  {url}{mark}')

    bad = [(s, u) for s, u in requests if s >= 400]
    print(f'\n=== 4xx/5xx 汇总（共 {len(bad)} 条）===')
    if not bad:
        print('无')
    for s, u in bad:
        print(f'{s}  {u}')

    # 关键判定：dashboard/stats 是否真的被请求过
    dash = [u for s, u in requests if 'dashboard/stats' in u]
    print(f'\n=== dashboard/stats 请求数: {len(dash)} ===')
    for u in dash:
        print(f'  {u}')

    # 前置断言：页面必须真的进了总览，否则"没有404"毫无意义（会假通过）
    on_dashboard = '/dashboard' in (path or '')
    rendered = c.js("return !!document.querySelector('.hero-stats-row')")
    print(f'\n[前置] 停在总览页={on_dashboard}  总览已渲染={rendered}')
    if not on_dashboard or not rendered:
        print('!! 未进入总览页，本次结果不可采信')
        return 2

    return 0 if not dash else 1


if __name__ == '__main__':
    sys.exit(main())
