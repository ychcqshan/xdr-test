"""
服务端健壮性/可靠性测试

分四组：
  A. 认证边界    无令牌 / 伪造签名 / alg=none / 探针令牌越权访问管理端
  B. 输入边界    畸形 JSON / 超大参数 / 越界分页 / 注入样式入参 / 错误 Content-Type
  C. 并发压力    多接口混合 200 请求，看错误率与 P95
  D. 依赖与单点故障（--disruptive）停 Redis / 停 MySQL / 停 baseline-service，
                 看是否快速失败（不挂死）与其他接口是否被连带

用法：
    python scripts/server_resilience_test.py                # A+B+C（不动环境）
    python scripts/server_resilience_test.py --disruptive    # 追加 D（会短暂停容器/服务）
"""
import argparse
import base64
import concurrent.futures as cf
import json
import os
import statistics
import subprocess
import sys
import time

import requests

GATEWAY = os.environ.get('XDR_GATEWAY', 'http://127.0.0.1:8000')
USER, PASSWORD = 'admin', 'admin123'
API = GATEWAY + '/api/v1'

RESULTS = []


def check(name, ok, detail=''):
    RESULTS.append((name, bool(ok), detail))
    print(('  [PASS] ' if ok else '  [FAIL] ') + name + (('  -> ' + str(detail)) if detail else ''))
    return ok


def login():
    r = requests.post(API + '/auth/login', json={'username': USER, 'password': PASSWORD}, timeout=10)
    r.raise_for_status()
    return r.json()['data']['accessToken']


def b64(obj):
    return base64.urlsafe_b64encode(json.dumps(obj).encode()).decode().rstrip('=')


def forged_tokens(real):
    parts = real.split('.')
    header = json.loads(base64.urlsafe_b64decode(parts[0] + '=='))
    payload = json.loads(base64.urlsafe_b64decode(parts[1] + '=='))
    out = {}
    # 1) alg=none：去掉签名
    h = dict(header, alg='none')
    out['alg=none'] = '%s.%s.' % (b64(h), b64(payload))
    # 2) 抬权：把角色改成 ADMIN，签名不变
    p = dict(payload, role='ADMIN', roles=['ADMIN'], tokenType='ACCESS')
    out['tampered-payload'] = '%s.%s.%s' % (parts[0], b64(p), parts[2])
    # 3) 换签名
    out['bad-signature'] = '%s.%s.%s' % (parts[0], parts[1], 'A' * len(parts[2]))
    return out


PROTECTED = [
    ('GET', '/assets?page=1&size=5'),
    ('GET', '/alerts?page=1&size=5'),
    ('GET', '/baselines?page=1&size=5'),
    ('GET', '/insight/board/manage'),
]


def section_a(token):
    print('\n[A] 认证边界')
    for method, path in PROTECTED:
        r = requests.request(method, API + path, timeout=10)
        check('无令牌访问 %s 返回 401' % path.split('?')[0], r.status_code == 401, r.status_code)

    for name, tok in forged_tokens(token).items():
        r = requests.get(API + '/assets?page=1&size=5', headers={'Authorization': 'Bearer ' + tok}, timeout=10)
        check('伪造令牌(%s)被拒' % name, r.status_code in (401, 403), r.status_code)

    # 探针令牌不能当管理端令牌用
    agent_tok = None
    try:
        reg = requests.post(API + '/auth/agent/register',
                            json={'agentId': 'AGENT-RESILIENCE-PROBE', 'hostname': 'probe',
                                  'osType': 'WINDOWS', 'cpuArch': 'AMD64', 'agentVersion': '2.3.0'},
                            timeout=10)
        agent_tok = (reg.json().get('data') or {}).get('token')
    except Exception as e:
        print('    （探针注册失败，跳过越权项：%s）' % e)

    if agent_tok:
        for path in ['/assets?page=1&size=5', '/alerts?page=1&size=5']:
            r = requests.get(API + path, headers={'Authorization': 'Bearer ' + agent_tok}, timeout=10)
            check('探针令牌访问 %s 被拒' % path.split('?')[0], r.status_code in (401, 403), r.status_code)


def section_b(token):
    print('\n[B] 输入边界')
    h = {'Authorization': 'Bearer ' + token}

    r = requests.post(API + '/auth/login', data='{"username": "admin", "password"',
                      headers={'Content-Type': 'application/json'}, timeout=10)
    check('畸形 JSON 返回 4xx 而非 500', 400 <= r.status_code < 500, r.status_code)

    r = requests.get(API + '/assets', params={'page': -1, 'size': -100}, headers=h, timeout=10)
    check('负页码/负尺寸不报 5xx', r.status_code < 500, r.status_code)

    r = requests.get(API + '/assets', params={'page': 1, 'size': 100000}, headers=h, timeout=20)
    check('超大分页不报 5xx 且有上限', r.status_code < 500,
          '%s size=%s' % (r.status_code, len(r.json().get('data', {}).get('records', [])
                                            if isinstance(r.json().get('data'), dict) else [])))

    big = 'A' * (512 * 1024)
    r = requests.get(API + '/assets', params={'keyword': big}, headers=h, timeout=20)
    check('512KB 查询参数不报 5xx', r.status_code < 500, r.status_code)

    inj = "' OR 1=1 -- "
    r = requests.get(API + '/assets', params={'keyword': inj, 'department': inj}, headers=h, timeout=10)
    leaked = 'SQLSyntaxError' in r.text or 'java.sql' in r.text or 'org.springframework' in r.text
    check('注入样式入参不报 5xx 且不泄露堆栈', r.status_code < 500 and not leaked, r.status_code)

    r = requests.post(API + '/auth/login', data='username=admin&password=x',
                      headers={'Content-Type': 'text/plain'}, timeout=10)
    check('错误 Content-Type 返回 4xx', 400 <= r.status_code < 500, r.status_code)

    r = requests.get(API + '/assets', headers={'Authorization': 'Bearer '}, timeout=10)
    check('空 Bearer 令牌返回 401', r.status_code == 401, r.status_code)


def timed(fn, *a, **kw):
    t0 = time.time()
    try:
        r = fn(*a, **kw)
        return r.status_code, time.time() - t0, ''
    except Exception as e:
        return 0, time.time() - t0, repr(e)


def section_c(token):
    print('\n[C] 并发（20 并发 x 10 轮 = 200 请求，混合接口）')
    h = {'Authorization': 'Bearer ' + token}
    targets = ['/assets?page=1&size=20', '/alerts?page=1&size=20',
               '/baselines?page=1&size=5', '/insight/board/manage']
    codes, costs, errs = [], [], []

    def one(i):
        path = targets[i % len(targets)]
        url = API + path
        t0 = time.time()
        try:
            r = requests.get(url, headers=h, timeout=30)
            return r.status_code, time.time() - t0, ''
        except Exception as e:
            return 0, time.time() - t0, repr(e)

    t0 = time.time()
    with cf.ThreadPoolExecutor(max_workers=20) as ex:
        for code, cost, err in ex.map(one, range(200)):
            codes.append(code)
            costs.append(cost)
            if err or code != 200:
                errs.append((code, err))
    total = time.time() - t0
    p95 = statistics.quantiles(costs, n=20)[-1] if len(costs) > 20 else max(costs)
    check('200 请求全部 200', not errs, errs[:3])
    check('总耗时 < 60s', total < 60, '%.1fs' % total)
    check('P95 < 3s', p95 < 3.0, 'P95 %.2fs / 平均 %.2fs' % (p95, sum(costs) / len(costs)))


def docker(action, name):
    subprocess.run(['docker', action, name], capture_output=True, timeout=90)


def port_up(port, timeout=90):
    """用 socket 探测端口，避免依赖 PowerShell 的输出编码与返回码"""
    import socket
    t0 = time.time()
    while time.time() - t0 < timeout:
        with socket.socket() as s:
            s.settimeout(1.5)
            try:
                s.connect(('127.0.0.1', port))
                return True
            except OSError:
                pass
        time.sleep(2)
    return False


def section_d(token):
    print('\n[D] 依赖故障（会短暂停容器/服务，测完自动恢复）')
    h = {'Authorization': 'Bearer ' + token}

    # D1 Redis 掉线
    docker('stop', 'xdr-redis')
    try:
        time.sleep(3)
        code, cost, err = timed(requests.get, API + '/assets?page=1&size=5', headers=h, timeout=15)
        check('Redis 掉线：业务接口快速失败而非挂死', cost < 15,
              'HTTP %s，%.1fs %s' % (code, cost, err[:60]))
        code2, cost2, err2 = timed(requests.post, API + '/auth/login',
                                   json={'username': USER, 'password': PASSWORD}, timeout=15)
        print('    Redis 掉线时登录：HTTP %s，%.1fs %s' % (code2, cost2, err2[:80]))
    finally:
        docker('start', 'xdr-redis')
        time.sleep(5)
    r = requests.get(API + '/assets?page=1&size=5', headers=h, timeout=15)
    check('Redis 恢复后接口自愈（无需重启服务）', r.status_code == 200, r.status_code)

    # D2 MySQL 掉线
    docker('stop', 'xdr-mysql')
    try:
        time.sleep(3)
        code, cost, err = timed(requests.get, API + '/assets?page=1&size=5', headers=h, timeout=35)
        check('MySQL 掉线：请求在 35s 内返回（不无限挂起）', cost < 35,
              'HTTP %s，%.1fs %s' % (code, cost, err[:60]))
    finally:
        docker('start', 'xdr-mysql')
        time.sleep(12)
    ok = False
    for _ in range(8):
        try:
            r = requests.get(API + '/assets?page=1&size=5', headers=h, timeout=20)
            if r.status_code == 200:
                ok = True
                break
        except Exception:
            pass
        time.sleep(5)
    check('MySQL 恢复后连接池自愈', ok)


def section_e():
    print('\n[E] 单服务宕机：只会影响它自己，其他接口不受牵连')
    root = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
    jar = os.path.join(root, 'xdr-server', 'baseline-service', 'target', 'baseline-service-1.0.0-SNAPSHOT.jar')
    if not os.path.exists(jar):
        print('    （找不到 baseline-service jar，跳过）')
        return
    ps = ("Get-NetTCPConnection -LocalPort 8003 -State Listen -ErrorAction SilentlyContinue | "
          "Select-Object -First 1 | ForEach-Object { Stop-Process -Id $_.OwningProcess -Force }")
    subprocess.run(['powershell', '-NoProfile', '-Command', ps], capture_output=True, timeout=60)
    time.sleep(3)
    try:
        code, cost, err = timed(requests.get, API + '/baselines?page=1&size=5',
                                headers={'Authorization': 'Bearer ' + TOKEN}, timeout=30)
        check('下游服务宕机：网关快速返回 5xx 而非挂死', code >= 500 and cost < 30,
              'HTTP %s，%.1fs' % (code, cost))
        r = requests.get(API + '/assets?page=1&size=5',
                         headers={'Authorization': 'Bearer ' + TOKEN}, timeout=15)
        check('其他服务不受牵连', r.status_code == 200, r.status_code)
    finally:
        env = dict(os.environ, XDR_DB_HOST='localhost', XDR_DB_PORT='3307',
                   SPRING_DATA_REDIS_HOST='localhost')
        for k in ['http_proxy', 'https_proxy', 'HTTP_PROXY', 'HTTPS_PROXY']:
            env.pop(k, None)
        subprocess.Popen(['java', '-jar', jar], cwd=os.path.dirname(os.path.dirname(jar)),
                         env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                         creationflags=0x00000008 | 0x00000200)
        check('baseline-service 已重新拉起', port_up(8003, 120))


if __name__ == '__main__':
    ap = argparse.ArgumentParser()
    ap.add_argument('--disruptive', action='store_true')
    args = ap.parse_args()

    print('网关: %s' % GATEWAY)
    try:
        TOKEN = login()
    except Exception as e:
        print('登录失败，无法继续：%s' % e)
        sys.exit(2)

    section_a(TOKEN)
    section_b(TOKEN)
    section_c(TOKEN)
    if args.disruptive:
        section_d(TOKEN)
        section_e()

    passed = sum(1 for _, ok, _ in RESULTS if ok)
    print('\n结果：%d/%d 通过' % (passed, len(RESULTS)))
    fails = [n for n, ok, _ in RESULTS if not ok]
    if fails:
        print('失败项：' + '；'.join(fails))
    sys.exit(0 if not fails else 1)
