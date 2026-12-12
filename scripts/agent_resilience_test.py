"""
探针通信层健壮性测试（故障注入）

不依赖真实服务端：本地起一个可控的 mock HTTP 服务，按用例切换
    ok / 500 / 401 / 连接拒绝 / 半开连接
验证四件事：
    1) 服务端故障时事件不丢（落本地 SQLite）
    2) 恢复后能补传并清理缓存
    3) 令牌失效能自动重注册并重试一次
    4) 本地缓存库损坏 / 并发写入时探针不崩

用法：
    python scripts/agent_resilience_test.py
    python scripts/agent_resilience_test.py --keep    # 保留临时目录便于排查
"""
import argparse
import gzip
import json
import os
import shutil
import sqlite3
import subprocess
import sys
import tempfile
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

BASE = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
SRC_AGENT = os.path.join(BASE, 'xdr-agent')

STATE = {
    'mode': 'ok',            # ok | fail500 | unauth | badrequest
    'token': 'TOKEN-OLD',
    'events': [],            # 已接收事件（解码后）
    'register_calls': 0,
    'event_calls': 0,
    'compressed': 0,
    'unauth_pending': False,
}


class Handler(BaseHTTPRequestHandler):
    protocol_version = 'HTTP/1.1'

    def log_message(self, *a):
        pass

    def _send(self, code, body=None):
        raw = json.dumps(body or {}).encode('utf-8')
        self.send_response(code)
        self.send_header('Content-Type', 'application/json')
        self.send_header('Content-Length', str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_POST(self):
        length = int(self.headers.get('Content-Length') or 0)
        raw = self.rfile.read(length) if length else b''
        if (self.headers.get('Content-Encoding') or '').lower() == 'gzip':
            try:
                raw = gzip.decompress(raw)
                STATE['compressed'] += 1
            except Exception:
                return self._send(400, {'code': 400, 'message': 'bad gzip'})

        if self.path.endswith('/auth/agent/register'):
            STATE['register_calls'] += 1
            STATE['token'] = 'TOKEN-NEW-%d' % STATE['register_calls']
            STATE['unauth_pending'] = False
            return self._send(200, {'code': 200, 'data': {
                'token': STATE['token'], 'agentId': 'AGENT-TEST-LOCAL'}})

        STATE['event_calls'] += 1

        if STATE['mode'] == 'fail500':
            return self._send(500, {'code': 500, 'message': 'simulated'})
        if STATE['mode'] == 'badrequest':
            return self._send(400, {'code': 400, 'message': 'rejected'})
        if STATE['mode'] == 'unauth' or STATE['unauth_pending']:
            auth = self.headers.get('Authorization') or ''
            if auth != 'Bearer ' + STATE['token']:
                return self._send(401, {'code': 401, 'message': 'token expired'})

        try:
            STATE['events'].append(json.loads(raw.decode('utf-8')))
        except Exception:
            return self._send(400, {'code': 400, 'message': 'bad json'})
        return self._send(200, {'code': 200, 'data': {'id': STATE['event_calls']}})

    def do_GET(self):
        return self._send(200, {'code': 200})


RESULTS = []


def check(name, ok, detail=''):
    RESULTS.append((name, bool(ok), detail))
    print(('  [PASS] ' if ok else '  [FAIL] ') + name + (('  -> ' + str(detail)) if detail else ''))
    return ok


def build_workspace():
    """把探针源码复制到临时目录，避免污染正在运行的真实探针（cache.db / .agent_token）"""
    tmp = tempfile.mkdtemp(prefix='xdr_resilience_')
    dst = os.path.join(tmp, 'xdr-agent')
    shutil.copytree(
        SRC_AGENT, dst,
        ignore=shutil.ignore_patterns(
            '__pycache__', 'dist*', 'build*', 'venv-build', 'logs', 'cache', 'cache.db',
            '.agent_token', '*.exe', '*.zip', '*.spec'),
    )
    cfg = {
        'agent': {'agent_id': 'AGENT-TEST-LOCAL', 'server_url': 'http://127.0.0.1:1',
                  're_register': False, 'command_interval': 10},
        'comm': {'retry_times': 2, 'retry_delay': 0, 'timeout': 3, 'compress': True,
                 'cache_days': 7, 'trust_env': False, 'proxy': ''},
        'logging': {'level': 'WARNING', 'file': 'logs/agent.log'},
    }
    import yaml
    with open(os.path.join(dst, 'config.yaml'), 'w', encoding='utf-8') as f:
        yaml.safe_dump(cfg, f, allow_unicode=True)
    return tmp, dst


def load_comm(dst, server_url):
    """在隔离目录导入通信模块（DB_PATH / token 路径都基于该目录）"""
    for m in [k for k in sys.modules if k == 'agent' or k.startswith('agent.')]:
        del sys.modules[m]
    sys.path.insert(0, dst)
    # 重写 config 的 server_url
    cfg_path = os.path.join(dst, 'config.yaml')
    import yaml
    with open(cfg_path, encoding='utf-8') as f:
        cfg = yaml.safe_load(f)
    cfg['agent']['server_url'] = server_url
    with open(cfg_path, 'w', encoding='utf-8') as f:
        yaml.safe_dump(cfg, f, allow_unicode=True)

    from agent.comm import comm_manager
    # 清掉可能残留的旧 token，确保从"无凭证"起步
    return comm_manager


def cache_count(dst):
    conn = sqlite3.connect(os.path.join(dst, 'cache.db'))
    try:
        return conn.execute('SELECT COUNT(*) FROM event_cache').fetchone()[0]
    finally:
        conn.close()


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--keep', action='store_true')
    args = ap.parse_args()

    tmp, dst = build_workspace()
    srv = ThreadingHTTPServer(('127.0.0.1', 0), Handler)
    port = srv.server_address[1]
    threading.Thread(target=srv.serve_forever, daemon=True).start()
    url = 'http://127.0.0.1:%d' % port
    print('mock 服务: %s   工作副本: %s\n' % (url, dst))

    try:
        cm = load_comm(dst, url)
        comm = cm.CommManager()

        # --- 1. 服务端 5xx -------------------------------------------------
        print('[1] 服务端 500：应重试 retry_times+1 次后落缓存，不抛异常')
        STATE['mode'] = 'fail500'
        before = STATE['event_calls']
        comm.report_event('ALERT', {'k': 'v1'}, priority='HIGH')
        tries = STATE['event_calls'] - before
        check('重试次数 = retry_times+1', tries == comm.retry_times + 1, '实际 %d 次' % tries)
        check('事件已落本地缓存', cache_count(dst) == 1, '缓存 %d 条' % cache_count(dst))

        # --- 2. 恢复后补传 ------------------------------------------------
        print('\n[2] 服务恢复：flush_cache 应补传成功并清空缓存')
        STATE['mode'] = 'ok'
        comm.flush_cache()
        check('缓存已清空', cache_count(dst) == 0, '剩余 %d 条' % cache_count(dst))
        check('服务端收到事件', any(e.get('eventData', {}).get('k') == 'v1' for e in STATE['events']))

        # --- 3. 401 自动重注册 --------------------------------------------
        print('\n[3] 令牌失效：401 后应自动重注册并重试一次成功')
        comm.token = 'TOKEN-STALE'
        STATE['token'] = 'TOKEN-SERVER'
        STATE['unauth_pending'] = True   # 让 mock 校验 Authorization，模拟令牌过期
        reg_before = STATE['register_calls']
        resp = comm.report_event('ALERT', {'k': 'v2'}, priority='HIGH')
        check('发生一次重注册', STATE['register_calls'] == reg_before + 1,
              '注册 %d 次' % (STATE['register_calls'] - reg_before))
        check('重试后上报成功', resp is not None and STATE['events'][-1]['eventData']['k'] == 'v2')
        token_file = os.path.join(dst, '.agent_token')
        saved = open(token_file, encoding='utf-8').read().strip() if os.path.exists(token_file) else ''
        check('新令牌已持久化', saved == STATE['token'], saved or '空')

        # --- 4. 连接拒绝 ---------------------------------------------------
        print('\n[4] 服务不可达（连接拒绝）：不应抛异常，事件落缓存')
        dead = load_comm(dst, 'http://127.0.0.1:1').CommManager()
        before_n = cache_count(dst)
        err = None
        try:
            dead.post('/api/v1/events', {'agentId': 'x', 'eventType': 'ALERT', 'eventData': {}})
        except Exception as e:
            err = e
        check('无异常抛出', err is None, repr(err) if err else '')
        check('事件落缓存', cache_count(dst) == before_n + 1, '%d -> %d' % (before_n, cache_count(dst)))

        # --- 5. 4xx 不重试、不缓存（设计行为） ------------------------------
        print('\n[5] 服务端 400：属请求本身有问题，应只发一次且不缓存')
        STATE['mode'] = 'badrequest'
        before_c = STATE['event_calls']
        before_n = cache_count(dst)
        comm.report_event('ALERT', {'k': 'bad'}, priority='HIGH')
        check('只发送一次', STATE['event_calls'] - before_c == 1, '实际 %d 次' % (STATE['event_calls'] - before_c))
        check('不写缓存（避免坏数据反复重放）', cache_count(dst) == before_n)

        # --- 6. 缓存库损坏 -------------------------------------------------
        print('\n[6] cache.db 损坏：应自愈重建，而不是启动即崩')
        bad_dir = os.path.join(tmp, 'xdr-agent-bad')
        shutil.copytree(dst, bad_dir, dirs_exist_ok=True)
        db = os.path.join(bad_dir, 'cache.db')
        if os.path.exists(db):
            os.remove(db)
        with open(db, 'wb') as f:
            f.write(b'not a sqlite file' * 100)
        err = None
        try:
            cm_bad = load_comm(bad_dir, url)
            cm_bad.CommManager()
        except Exception as e:
            err = e
            traceback.print_exc(limit=2)
        check('构造不抛异常（坏库自动备份并重建）', err is None, repr(err) if err else '')
        if err is None:
            check('重建后可写入', cache_count(bad_dir) == 0)

        # --- 7. 并发写缓存 -------------------------------------------------
        print('\n[7] 并发写入：20 线程 x 5 条，应全部落库且不报 database is locked')
        STATE['mode'] = 'fail500'
        before_n = cache_count(dst)
        errors = []

        def worker(i):
            try:
                for j in range(5):
                    comm.report_event('ALERT', {'k': 'c%d-%d' % (i, j)}, priority='LOW')
            except Exception as e:
                errors.append(repr(e))

        ts = [threading.Thread(target=worker, args=(i,)) for i in range(20)]
        [t.start() for t in ts]
        [t.join() for t in ts]
        added = cache_count(dst) - before_n
        check('无异常', not errors, errors[:3])
        check('100 条全部落库', added == 100, '实际新增 %d' % added)

        # --- 8. 过期缓存清理 -----------------------------------------------
        print('\n[8] 超过 cache_days 的缓存：补传时应丢弃而不是重放')
        conn = sqlite3.connect(os.path.join(dst, 'cache.db'))
        conn.execute('DELETE FROM event_cache')   # 清空第 7 步留下的积压，只看陈旧判定
        conn.execute("INSERT INTO event_cache (endpoint, payload, created_at) VALUES (?,?, datetime('now','-8 days'))",
                     ('/api/v1/events', json.dumps({'agentId': 'x', 'eventType': 'ALERT', 'eventData': {'k': 'stale'}})))
        conn.commit()
        conn.close()
        STATE['mode'] = 'ok'
        comm.flush_cache()
        check('陈旧事件未被上报', not any(e.get('eventData', {}).get('k') == 'stale' for e in STATE['events']))
        check('陈旧事件已从库中删除', cache_count(dst) == 0, '剩余 %d 条' % cache_count(dst))

        # --- 9. gzip 压缩链路 ----------------------------------------------
        print('\n[9] 压缩上报：Content-Encoding 为 gzip 且服务端可解')
        STATE['compressed'] = 0
        comm.post('/api/v1/events', {'agentId': 'x', 'eventType': 'ALERT', 'eventData': {'k': 'gz'}})
        check('服务端收到 gzip 请求体', STATE['compressed'] == 1, '%d 次' % STATE['compressed'])

        # --- 10. 半开连接（读到一半断开） -----------------------------------
        print('\n[10] 极端情况：端口可连但不应答（超时）应在 timeout 内失败并缓存')
        import socket
        sock = socket.socket()
        sock.bind(('127.0.0.1', 0))
        sock.listen(5)
        hang_port = sock.getsockname()[1]
        hang = load_comm(dst, 'http://127.0.0.1:%d' % hang_port).CommManager()
        hang.timeout = 1
        t0 = time.time()
        before_n = cache_count(dst)
        try:
            hang.post('/api/v1/events', {'agentId': 'x', 'eventType': 'ALERT', 'eventData': {'k': 'hang'}})
        except Exception as e:
            check('无异常抛出', False, repr(e))
        cost = time.time() - t0
        check('在 3 秒内放弃（timeout=1，重试 2 次）', cost < 3.5, '耗时 %.1fs' % cost)
        check('事件落缓存', cache_count(dst) == before_n + 1)
        sock.close()

    finally:
        srv.shutdown()
        passed = sum(1 for _, ok, _ in RESULTS if ok)
        print('\n结果：%d/%d 通过' % (passed, len(RESULTS)))
        fails = [n for n, ok, _ in RESULTS if not ok]
        if fails:
            print('失败项：' + '；'.join(fails))
        if args.keep:
            print('临时目录保留：%s' % tmp)
        else:
            shutil.rmtree(tmp, ignore_errors=True)
        return 0 if not fails else 1


if __name__ == '__main__':
    sys.exit(main())
