"""把构建产物本地跑起来做验收：静态文件 + /api 反代到网关 + SPA 回退。

用途：发布前验证 xdr-release-vX.Y.Z/frontend 这份**编译产物**能不能用，
而不是只验证 Vite 开发服务器。生产环境是 Nginx 干这三件事，这里用 60 行 Python 对齐行为。

    python scripts/serve_dist.py [--root xdr-release-v2.9.0/frontend] [--port 5274] [--api http://127.0.0.1:8000]
"""
import argparse
import http.server
import os
import socketserver
import sys
import urllib.error
import urllib.request

API = "http://127.0.0.1:8000"
ROOT = ""


class Handler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *a, **kw):
        super().__init__(*a, directory=ROOT, **kw)

    def log_message(self, fmt, *args):  # 安静一点，只留错误
        if args and str(args[1]).startswith(("4", "5")):
            sys.stderr.write("%s\n" % (fmt % args))

    def _proxy(self):
        length = int(self.headers.get("Content-Length") or 0)
        body = self.rfile.read(length) if length else None
        url = API + self.path
        req = urllib.request.Request(url, data=body, method=self.command)
        for k, v in self.headers.items():
            if k.lower() not in ("host", "content-length", "accept-encoding", "connection"):
                req.add_header(k, v)
        try:
            with urllib.request.urlopen(req, timeout=120) as resp:
                data = resp.read()
                self.send_response(resp.status)
                for k, v in resp.headers.items():
                    if k.lower() not in ("transfer-encoding", "connection", "content-encoding", "content-length"):
                        self.send_header(k, v)
                self.send_header("Content-Length", str(len(data)))
                self.end_headers()
                self.wfile.write(data)
        except urllib.error.HTTPError as e:
            data = e.read()
            self.send_response(e.code)
            for k, v in e.headers.items():
                if k.lower() not in ("transfer-encoding", "connection", "content-encoding", "content-length"):
                    self.send_header(k, v)
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)
        except Exception as e:
            # 这里的 message 绝对不能进状态行。
            #
            # send_error(code, message) 会把 message 拼进 "HTTP/1.1 502 <message>"，
            # 而状态行按规范只能是 latin-1。Windows 中文环境下后端没起来时，
            # ConnectionRefusedError 的消息本身就是中文
            # （"由于目标计算机积极拒绝，无法连接。"），拼进去直接抛
            # UnicodeEncodeError —— 这个二次异常把原始错误彻底吃掉，
            # 浏览器侧只看到"连接被重置"，完全看不到"后端没起来"这个真正原因。
            # 而"验证编译产物时后端没起"恰恰是最常见的失败场景。
            #
            # 所以：状态行写死的英文，真实原因进 body（UTF-8 + 显式 charset）。
            body = ("proxy failed: %s" % e).encode("utf-8", "replace")
            self.send_response(502, "Bad Gateway")
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

    def end_headers(self):
        # 静态文件一律不缓存：重构建后 index.html 若被浏览器复用旧副本，
        # 会去引用已删除的 hash chunk，表现为整页白屏，很容易被误判成代码打崩了。
        self.send_header("Cache-Control", "no-store, no-cache, must-revalidate, max-age=0")
        self.send_header("Pragma", "no-cache")
        super().end_headers()

    def do_GET(self):
        if self.path.startswith("/api/"):
            return self._proxy()
        path = self.translate_path(self.path)
        # SPA 回退：/insight /assets 这类前端路由交给 index.html
        if not os.path.exists(path) or os.path.isdir(path):
            if "." not in os.path.basename(self.path.split("?")[0]):
                self.path = "/index.html"
        return super().do_GET()

    def do_POST(self):
        return self._proxy()

    def do_PATCH(self):
        return self._proxy()

    def do_PUT(self):
        return self._proxy()

    def do_DELETE(self):
        return self._proxy()


class Server(socketserver.ThreadingTCPServer):
    allow_reuse_address = True
    daemon_threads = True


def main():
    global API, ROOT
    ap = argparse.ArgumentParser()
    ap.add_argument("--root", default=os.path.join(os.path.dirname(os.path.dirname(os.path.abspath(__file__))),
                                                   "xdr-release-v2.9.0", "frontend"))
    ap.add_argument("--port", type=int, default=5274)
    ap.add_argument("--api", default="http://127.0.0.1:8000")
    a = ap.parse_args()
    API = a.api
    ROOT = os.path.abspath(a.root)
    if not os.path.isdir(ROOT):
        print("构建产物目录不存在: %s" % ROOT)
        return 1
    print("serving %s at http://127.0.0.1:%d  (api -> %s)" % (ROOT, a.port, API))
    Server(("127.0.0.1", a.port), Handler).serve_forever()
    return 0


if __name__ == "__main__":
    sys.exit(main())
