#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""探针远程升级端到端验收（Windows Python 探针）

流程：
  1. 管理端登录，上传本地产出的探针安装包为升级包（平台 windows / x86_64）
  2. 在临时目录部署一份探针（独立安装目录，单实例互斥不冲突），等待注册并拿到 agentId
  3. 灰度下发升级任务，等待探针 下载 → SHA-256 校验 → 替换 → 重启 → 回传 SUCCESS
  4. 校验网关对 AGENT 令牌的越权拦截（他人任务 403 / 管理端接口 403）

用法：
  python scripts/agent_upgrade_test.py --exe xdr-agent/dist/xdr-agent-win.exe --version 2.5.0
"""
import argparse
import hashlib
import io
import json
import os
import re
import shutil
import subprocess
import sys
import time
import uuid

import requests

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


def load_agent_module_paths():
    return os.path.join(ROOT, 'xdr-agent')


class Runner:
    def __init__(self, args):
        self.args = args
        self.base = args.base_url.rstrip('/')
        self.s = requests.Session()
        self.s.trust_env = False  # 防本机代理劫持
        self.passed = 0
        self.failed = []

    def check(self, name, ok, detail=''):
        if ok:
            self.passed += 1
            print(f'  [PASS] {name}' + (f' — {detail}' if detail else ''))
        else:
            self.failed.append(name)
            print(f'  [FAIL] {name}' + (f' — {detail}' if detail else ''))

    def api(self, method, path, token=None, **kw):
        headers = kw.pop('headers', {})
        if token:
            headers['Authorization'] = f'Bearer {token}'
        return self.s.request(method, self.base + path, headers=headers, timeout=kw.pop('timeout', 120), **kw)

    @staticmethod
    def sha256(path):
        h = hashlib.sha256()
        with open(path, 'rb') as f:
            for chunk in iter(lambda: f.read(1 << 20), b''):
                h.update(chunk)
        return h.hexdigest()

    def login(self):
        r = self.api('POST', '/api/v1/auth/login',
                     json={'username': self.args.username, 'password': self.args.password})
        data = (r.json() or {}).get('data') or {}
        self.user_token = data.get('token') or data.get('accessToken') or ''
        self.check('管理端登录', r.status_code == 200 and bool(self.user_token), f'HTTP {r.status_code}')
        return self.user_token

    def upload_package(self):
        exe_path = self.args.package or self.args.exe
        name = os.path.basename(exe_path)
        with open(exe_path, 'rb') as f:
            content = f.read()
        files = {'file': (name, io.BytesIO(content), 'application/octet-stream')}
        data = {'version': self.args.version, 'platform': 'windows',
                'arch': 'x86_64', 'releaseNotes': 'agent upgrade e2e'}
        r = self.api('POST', '/api/v1/upgrades/packages/upload',
                     token=self.user_token, files=files, data=data)
        pkg = (r.json() or {}).get('data') or {}
        self.pkg = pkg
        expect_sha = hashlib.sha256(content).hexdigest()
        self.check('上传升级包并计算 SHA-256', r.status_code == 200 and pkg.get('id') and pkg.get('checksum') == expect_sha,
                   f"id={str(pkg.get('id'))[:8]} size={pkg.get('fileSize')}")
        return pkg.get('id')

    def deploy_agent(self):
        workdir = os.path.abspath(self.args.workdir)
        if os.path.isdir(workdir):
            shutil.rmtree(workdir, ignore_errors=True)
        os.makedirs(workdir, exist_ok=True)
        exe_name = os.path.basename(self.args.exe)
        target = os.path.join(workdir, exe_name)
        shutil.copy2(self.args.exe, target)
        template = os.path.join(ROOT, 'xdr-agent', 'packaging', 'config.template.yaml')
        with open(template, 'r', encoding='utf-8') as f:
            cfg_text = f.read()
        cfg_text = re.sub(r'^(\s*server_url:\s*).*$', rf'\g<1>"{self.base}"', cfg_text, flags=re.M)
        cfg_text = re.sub(r'^(\s*agent_id:\s*).*$', r'\g<1>""', cfg_text, flags=re.M)
        with open(os.path.join(workdir, 'config.yaml'), 'w', encoding='utf-8') as f:
            f.write(cfg_text)
        log_path = os.path.join(workdir, 'stdout.log')
        log_f = open(log_path, 'wb')
        proc = subprocess.Popen([target], cwd=workdir, stdout=log_f, stderr=subprocess.STDOUT)
        self.agent_proc = proc
        self.workdir = workdir
        self.agent_exe_name = exe_name
        self.log_path = log_path
        # 等注册回写 agent_id
        cfg_path = os.path.join(workdir, 'config.yaml')
        deadline = time.time() + 60
        agent_id = ''
        while time.time() < deadline:
            try:
                with open(cfg_path, 'r', encoding='utf-8') as f:
                    m = re.search(r'^\s*agent_id:\s*["\']?(AGENT-[0-9A-F]+)', f.read(), re.M)
                if m:
                    agent_id = m.group(1)
                    break
            except OSError:
                pass
            if proc.poll() is not None:
                break
            time.sleep(1)
        self.agent_id = agent_id
        agent_log = os.path.join(workdir, 'logs', 'agent.log')
        ok = bool(agent_id)
        self.check('临时探针启动并完成注册', ok, f'agentId={agent_id or "-"} pid={proc.pid}')
        return ok

    def rollout(self, pkg_id):
        r = self.api('POST', f'/api/v1/upgrades/packages/{pkg_id}/rollout',
                     token=self.user_token,
                     json={'agentIds': [self.agent_id], 'percent': 100})
        data = (r.json() or {}).get('data') or {}
        self.check('灰度下发升级任务', r.status_code == 200 and (data.get('created') or 0) >= 1,
                   f'created={data.get("created")} skipped={data.get("skipped")}')

    def find_task(self, pkg_id):
        r = self.api('GET', '/api/v1/upgrades/tasks', token=self.user_token, params={'limit': 100})
        tasks = (r.json() or {}).get('data') or []
        for t in tasks:
            if t.get('agentId') == self.agent_id and t.get('packageId') == pkg_id:
                return t
        return None

    def wait_task(self, pkg_id, timeout=210):
        deadline = time.time() + timeout
        seen = []
        last = None
        while time.time() < deadline:
            t = self.find_task(pkg_id)
            if t:
                cur = (t.get('status'), t.get('progress'))
                if not seen or seen[-1] != cur:
                    seen.append(cur)
                    print(f'    task status: {cur[0]} progress={cur[1]} err={t.get("errorMessage")}')
                last = t
                if t.get('status') in ('SUCCESS', 'FAILED'):
                    break
            time.sleep(2)
        self.task = last
        self.check('升级任务进入终态', bool(last) and last.get('status') == 'SUCCESS',
                   f'status={last.get("status") if last else None} '
                   f'progress={last.get("progress") if last else None} '
                   f'error={last.get("errorMessage") if last else None}')
        return last

    def wait_restart_confirm(self, timeout=240):
        """升级替换脚本重启新版本后，新进程应完成首次心跳并回传 SUCCESS"""
        deadline = time.time() + timeout
        confirmed = False
        while time.time() < deadline:
            t = self.find_task(self.pkg_id)
            if t and t.get('status') == 'SUCCESS':
                confirmed = True
                break
            time.sleep(1)
        self.task = self.find_task(self.pkg_id) or self.task
        self.check('新版本启动后回传升级成功', confirmed,
                   f'status={self.task.get("status")} progress={self.task.get("progress")}')
        # 校验目标 exe 已被替换为升级包内容
        target = os.path.join(self.workdir, self.agent_exe_name)
        same = os.path.exists(target) and self.sha256(target) == self.pkg.get('checksum')
        self.check('探针 exe 已替换为升级包内容', same,
                   f'sha256={self.sha256(target)[:16] if os.path.exists(target) else "-"}…')
        # 校验进程仍在运行（新进程或回滚后的旧进程）
        try:
            import psutil
            alive = [p for p in psutil.process_iter(['pid', 'exe'])
                     if (p.info.get('exe') or '').lower() == os.path.abspath(target).lower()]
        except Exception:
            alive = []
        self.check('探针重启后进程存活', len(alive) >= 1, f'pid={[p.info["pid"] for p in alive]}')
        return confirmed

    def check_logs(self):
        log_file = os.path.join(self.workdir, 'logs', 'agent.log')
        text = ''
        try:
            with open(log_file, 'r', encoding='utf-8', errors='replace') as f:
                text = f.read()
        except OSError:
            pass
        checks = [
            ('日志记录发现升级任务', '发现升级任务' in text),
            ('日志记录升级包校验通过', '升级包校验通过' in text),
            ('日志记录新版本预检通过', '新版本预检通过' in text),
            ('日志记录升级安装启动并退出重启', '升级安装已启动' in text),
            ('日志记录新版本启动确认成功', '远程升级成功' in text),
            ('同一 agentId 未变（未重新注册）', self.agent_id in text),
        ]
        for name, ok in checks:
            self.check(name, ok)

    def gateway_checks(self):
        token_path = os.path.join(self.workdir, '.agent_token')
        token = open(token_path, 'r', encoding='utf-8').read().strip() if os.path.exists(token_path) else ''
        self.check('读取到升级后的 Agent 令牌', bool(token), f'len={len(token)}')
        if not token:
            return
        other = f'AGENT-OTHER{uuid.uuid4().hex[:10].upper()}'
        r = self.api('GET', f'/api/v1/upgrades/tasks/pending/{self.agent_id}', token=token)
        self.check('AGENT 令牌可拉取自己的升级任务', r.status_code == 200, f'HTTP {r.status_code}')
        r = self.api('GET', f'/api/v1/upgrades/tasks/pending/{other}', token=token)
        self.check('AGENT 令牌拉取他人任务被拒', r.status_code == 403, f'HTTP {r.status_code}')
        r = self.api('GET', '/api/v1/upgrades/packages', token=token)
        self.check('AGENT 令牌访问管理端升级包列表被拒', r.status_code == 403, f'HTTP {r.status_code}')
        r = self.api('GET', f'/api/v1/upgrades/tasks/pending/{self.agent_id}', token=self.user_token)
        self.check('管理端令牌访问 Agent 专属升级接口被拒', r.status_code == 403, f'HTTP {r.status_code}')

    def cleanup(self):
        try:
            import psutil
        except Exception:
            return
        target = os.path.abspath(os.path.join(self.workdir, self.agent_exe_name)).lower()
        for p in psutil.process_iter(['pid', 'exe']):
            try:
                if (p.info.get('exe') or '').lower() == target:
                    p.terminate()
            except Exception:
                pass

    def run(self):
        if not self.login():
            return False
        pkg_id = self.upload_package()
        if not pkg_id:
            return False
        self.pkg_id = pkg_id
        if not self.deploy_agent():
            self.dump_agent_log()
            return False
        self.rollout(pkg_id)
        # 先等新版本回传 SUCCESS（替换脚本会重启探针），再核对日志
        self.wait_restart_confirm()
        self.check_logs()
        self.gateway_checks()
        self.dump_agent_log(tail=30)
        return not self.failed

    def dump_agent_log(self, tail=15):
        p = os.path.join(self.workdir, 'logs', 'agent.log') if getattr(self, 'workdir', None) else None
        if p and os.path.exists(p):
            print(f'  ---- {p} (tail) ----')
            with open(p, 'r', encoding='utf-8', errors='replace') as f:
                lines = f.read().splitlines()
            for line in lines[-tail:]:
                print('   ', line[-220:])


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--base-url', default=os.environ.get('XDR_BASE_URL', 'http://127.0.0.1:8000'))
    ap.add_argument('--username', default=os.environ.get('XDR_USER', 'admin'))
    ap.add_argument('--password', default=os.environ.get('XDR_PASSWORD', 'admin123'))
    ap.add_argument('--exe', default=os.path.join(ROOT, 'xdr-agent', 'dist', 'xdr-agent-win.exe'))
    ap.add_argument('--package', default='', help='作为升级包上传的文件（默认同 --exe）')
    ap.add_argument('--version', default='2.5.0')
    ap.add_argument('--workdir', default=os.path.join(ROOT, '.tmp-upgrade-py'))
    args = ap.parse_args()

    runner = Runner(args)
    ok = False
    try:
        ok = runner.run()
    finally:
        runner.cleanup()
    print(f'\n升级端到端结果: passed={runner.passed} failed={len(runner.failed)}')
    if runner.failed:
        print('失败项:', ', '.join(runner.failed))
    return 0 if ok else 1


if __name__ == '__main__':
    sys.exit(main())
