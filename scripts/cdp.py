"""极简 CDP 客户端：连本机已开的 Chrome 调试端口，做 evaluate / screenshot / 点击。

不引入 playwright：机器上已有带 --remote-debugging-port 的 Chrome，
这里只需要 Runtime.evaluate + Page.captureScreenshot 就够做界面自测。
"""
import base64
import json
import os
import time
import urllib.request

import websocket


class CDP:
    def __init__(self, port=9555, url_contains=None, ws_url=None):
        self.port = port
        self._id = 0
        if ws_url is None:
            ws_url = self._pick(url_contains)
        self.ws = websocket.create_connection(ws_url, timeout=60, max_size=64 * 1024 * 1024)
        self.send("Page.enable")
        self.send("Runtime.enable")

    def _pick(self, url_contains):
        pages = self._pages()
        if url_contains:
            for p in pages:
                if url_contains in p.get("url", ""):
                    return p["webSocketDebuggerUrl"]
        if pages:
            return pages[0]["webSocketDebuggerUrl"]
        # 浏览器里一个标签页都没有（被关掉或刚启动）时自建一个，避免测试因环境状态失败
        req = urllib.request.Request(
            "http://127.0.0.1:%d/json/new?url=about:blank" % self.port, method="PUT")
        with urllib.request.urlopen(req, timeout=5) as r:
            return json.load(r)["webSocketDebuggerUrl"]

    def _pages(self):
        with urllib.request.urlopen("http://127.0.0.1:%d/json/list" % self.port, timeout=5) as r:
            pages = json.load(r)
        return [p for p in pages if p.get("type") == "page"]

    def send(self, method, **params):
        self._id += 1
        mid = self._id
        self.ws.send(json.dumps({"id": mid, "method": method, "params": params}))
        while True:
            msg = json.loads(self.ws.recv())
            if msg.get("id") == mid:
                if "error" in msg:
                    raise RuntimeError("%s -> %s" % (method, msg["error"]))
                return msg.get("result", {})

    def ev(self, expression, await_promise=True):
        r = self.send("Runtime.evaluate", expression=expression, returnByValue=True,
                      awaitPromise=await_promise)
        if r.get("exceptionDetails"):
            raise RuntimeError(json.dumps(r["exceptionDetails"], ensure_ascii=False)[:600])
        return r.get("result", {}).get("value")

    def js(self, fn_body, await_promise=True):
        """把一个函数体包成立即执行，减少手写 IIFE"""
        return self.ev("(async () => { %s })()" % fn_body, await_promise)

    def navigate(self, url, wait=1.5):
        self.send("Page.navigate", url=url)
        time.sleep(wait)

    def shot(self, path, full=False):
        params = {"format": "png"}
        if full:
            params["captureBeyondViewport"] = True
        r = self.send("Page.captureScreenshot", **params)
        data = base64.b64decode(r["data"])
        os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        with open(path, "wb") as f:
            f.write(data)
        return path

    def click(self, selector, index=0):
        return self.js(
            "const els = document.querySelectorAll(%s);"
            "if (!els[%d]) return 'no-el';"
            "els[%d].scrollIntoView({block:'center'});"
            "els[%d].click(); return 'ok';" % (json.dumps(selector), index, index, index)
        )

    def text(self, selector):
        return self.js(
            "const el = document.querySelector(%s); return el ? el.innerText : null;" % json.dumps(selector)
        )

    def type_into(self, selector, value):
        return self.js(
            """
            const el = document.querySelector(%s);
            if (!el) return 'no-el';
            el.focus();
            const proto = el.tagName === 'TEXTAREA' ? HTMLTextAreaElement.prototype : HTMLInputElement.prototype;
            const setter = Object.getOwnPropertyDescriptor(proto, 'value').set;
            setter.call(el, %s);
            el.dispatchEvent(new Event('input', {bubbles: true}));
            el.dispatchEvent(new Event('change', {bubbles: true}));
            return 'ok';
            """ % (json.dumps(selector), json.dumps(value))
        )

    def wait_for(self, selector, timeout=20, interval=0.3):
        end = time.time() + timeout
        while time.time() < end:
            try:
                if self.js("return !!document.querySelector(%s);" % json.dumps(selector)):
                    return True
            except Exception:
                pass
            time.sleep(interval)
        return False

    def wait_text(self, selector, contains, timeout=25, interval=0.4):
        end = time.time() + timeout
        while time.time() < end:
            t = self.text(selector) or ""
            if contains in t:
                return True
            time.sleep(interval)
        return False

    def console_errors(self):
        """读取挂在 window 上的错误收集（由 install_error_hook 注入）"""
        return self.js("return (window.__errs || []).slice(-20);")

    def install_error_hook(self):
        return self.js(
            "if (!window.__errHooked) { window.__errs = []; window.__errHooked = true;"
            "window.addEventListener('error', e => window.__errs.push(String(e.message)));"
            "window.addEventListener('unhandledrejection', e => window.__errs.push('promise: ' + String(e.reason)));"
            "} return 'ok';"
        )

    def close(self):
        try:
            self.ws.close()
        except Exception:
            pass
