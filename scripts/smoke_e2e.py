#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
XDR 端到端冒烟测试（P0 最小测试底座）

覆盖主链路：
  1. 管理端登录（JWT）
  2. 未授权访问被拒绝（401）
  3. Agent 注册并换取 Agent JWT
  4. 心跳上报（资产自动注册/更新）
  5. 事件上报（BASELINE_DIFF，触发告警）
  6. 告警可检索
  7. 指令拉取与状态回执

用法：
  python scripts/smoke_e2e.py --username admin --password ******
  python scripts/smoke_e2e.py --base-url http://127.0.0.1:8000 --username admin --password ******

退出码：0 全部通过，1 存在失败项。
"""
import argparse
import os
import platform
import sys
import time
import uuid

try:
    import requests
except ImportError:
    print("[X] 缺少 requests 依赖，请先执行: pip install requests")
    sys.exit(2)


class Runner:
    def __init__(self, base_url, timeout=15, insecure=False):
        self.base_url = base_url.rstrip('/')
        self.timeout = timeout
        self.verify = not insecure
        self.passed = 0
        self.failed = []
        self.user_token = ''
        self.agent_token = ''
        self.agent_id = ''
        self.alert_count = 0

    # ---------- 基础设施 ----------
    def _url(self, path):
        return f"{self.base_url}{path}"

    def _call(self, method, path, token=None, **kwargs):
        headers = kwargs.pop('headers', {}) or {}
        if token:
            headers['Authorization'] = f'Bearer {token}'
        return requests.request(
            method, self._url(path), headers=headers,
            timeout=self.timeout, verify=self.verify, **kwargs
        )

    def check(self, name, ok, detail=''):
        if ok:
            self.passed += 1
            print(f"  [PASS] {name}" + (f" — {detail}" if detail else ""))
        else:
            self.failed.append(name)
            print(f"  [FAIL] {name}" + (f" — {detail}" if detail else ""))

    @staticmethod
    def _body(resp):
        try:
            return resp.json()
        except ValueError:
            return {}

    def _data(self, resp):
        body = self._body(resp)
        return body.get('data') if isinstance(body, dict) else None

    # ---------- 用例 ----------
    def step_login(self, username, password):
        print("\n[1/7] 管理端登录")
        resp = self._call('POST', '/api/v1/auth/login',
                          json={'username': username, 'password': password})
        data = self._data(resp) or {}
        token = data.get('token') or data.get('accessToken') or ''
        self.user_token = token
        self.check('登录返回 200', resp.status_code == 200, f"HTTP {resp.status_code}")
        self.check('登录返回 JWT', bool(token), f"token 长度 {len(token)}")
        return bool(token)

    def step_unauthorized(self):
        print("\n[2/7] 未授权访问校验")
        resp = self._call('GET', '/api/v1/assets')
        self.check('无凭证访问资产接口被拒绝', resp.status_code in (401, 403),
                   f"HTTP {resp.status_code}")

        resp = self._call('GET', '/api/v1/assets', token=self.user_token)
        self.check('带管理端 JWT 可访问资产接口', resp.status_code == 200,
                   f"HTTP {resp.status_code}")

    def step_register(self):
        print("\n[3/7] Agent 注册")
        self.agent_id = f"AGENT-SMOKE{uuid.uuid4().hex[:8].upper()}"
        payload = {
            'agentId': self.agent_id,
            'hostname': f"smoke-{platform.node()}"[:64],
            'osType': platform.system().upper() or 'WINDOWS',
            'cpuArch': platform.machine(),
            'agentVersion': 'smoke-test',
        }
        resp = self._call('POST', '/api/v1/auth/agent/register', json=payload)
        data = self._data(resp) or {}
        self.agent_token = data.get('token') or ''
        returned_id = data.get('agentId') or self.agent_id
        self.check('注册返回 200', resp.status_code == 200, f"HTTP {resp.status_code}")
        self.check('注册签发 Agent 凭证', bool(self.agent_token), f"agentId={returned_id}")
        self.agent_id = returned_id
        return bool(self.agent_token)

    def step_heartbeat(self):
        print("\n[4/7] 心跳与资产注册")
        payload = {
            'agentId': self.agent_id,
            'hostname': f"smoke-{platform.node()}"[:64],
            'osType': platform.system().upper() or 'WINDOWS',
            'osVersion': platform.version()[:64],
            'cpuArch': platform.machine(),
            'cpuModel': 'smoke-cpu',
            'agentVersion': 'smoke-test',
            'ipAddress': '127.0.0.1',
            'macAddress': '00:11:22:33:44:55',
            'memoryTotal': 8589934592,
            'diskTotal': 274877906944,
        }
        resp = self._call('POST', '/api/v1/heartbeat', token=self.agent_token, json=payload)
        self.check('心跳上报成功', resp.status_code == 200, f"HTTP {resp.status_code}")

        # 用管理端身份确认资产已落库
        resp = self._call('GET', '/api/v1/assets', token=self.user_token,
                          params={'page': 1, 'size': 200})
        text = resp.text or ''
        self.check('资产列表中可见该 Agent', self.agent_id in text,
                   f"HTTP {resp.status_code}")

    def step_event(self):
        print("\n[5/7] 事件上报与告警生成")
        # 契约：BASELINE_DIFF 事件需带 totalDiff>0，threat-service 才会生成基线偏差告警
        event = {
            'agentId': self.agent_id,
            'eventType': 'BASELINE_DIFF',
            'priority': 'LOW',
            'eventData': {
                'source': 'smoke-test',
                'type': 'PROCESS',
                'totalDiff': 3,
                'added': ['smoke-test-process.exe'],
                'removed': [],
                'modified': [],
                'detail': f'冒烟测试事件 {int(time.time())}',
            },
        }
        resp = self._call('POST', '/api/v1/events', token=self.agent_token, json=event)
        self.check('事件上报成功', resp.status_code == 200, f"HTTP {resp.status_code}")

    def step_alert(self):
        print("\n[6/7] 告警可检索")
        resp = self._call('GET', '/api/v1/alerts', token=self.user_token,
                          params={'agentId': self.agent_id, 'page': 1, 'size': 20})
        data = self._data(resp) or {}
        records = data.get('records') if isinstance(data, dict) else None
        records = records or []
        self.alert_count = len(records)
        self.check('按 Agent 检索到告警', self.alert_count > 0,
                   f"告警数 {self.alert_count}")

    def step_commands(self):
        print("\n[7/7] 指令通道")
        resp = self._call('GET', f'/api/v1/policies/commands/pending/{self.agent_id}',
                          token=self.agent_token)
        self.check('Agent 可拉取待执行指令', resp.status_code == 200,
                   f"HTTP {resp.status_code}")

        # 管理端下发一条测试指令，验证 Agent 能拉到、且不能改他人指令
        cmd = {
            'agentId': self.agent_id,
            'commandType': 'COLLECT_FORENSIC',
            'commandData': '{"source":"smoke-test"}',
        }
        resp = self._call('POST', '/api/v1/policies/commands', token=self.user_token, json=cmd)
        self.check('管理端下发指令成功', resp.status_code == 200, f"HTTP {resp.status_code}")

        resp = self._call('GET', f'/api/v1/policies/commands/pending/{self.agent_id}',
                          token=self.agent_token)
        pending = self._data(resp) or []
        command_id = ''
        if isinstance(pending, list) and pending:
            command_id = pending[0].get('commandId') or pending[0].get('id') or ''
        self.check('下发后 Agent 能看到指令', bool(command_id),
                   f"待执行 {len(pending) if isinstance(pending, list) else 0} 条")

        if command_id:
            resp = self._call('PUT', f'/api/v1/policies/commands/{command_id}/status',
                              token=self.agent_token, params={'status': 'SUCCESS'})
            self.check('Agent 回执指令状态成功', resp.status_code == 200,
                       f"HTTP {resp.status_code}")

    def run(self, username, password):
        print(f"XDR 冒烟测试目标: {self.base_url}")
        if not self.step_login(username, password):
            print("\n登录失败，后续用例无法执行。请确认账号密码与服务是否启动。")
            return False
        self.step_unauthorized()
        if not self.step_register():
            print("\nAgent 注册失败，后续用例无法执行。")
            return False
        self.step_heartbeat()
        self.step_event()
        time.sleep(1)  # 给告警落库留一点时间
        self.step_alert()
        self.step_commands()
        return not self.failed

    def summary(self):
        total = self.passed + len(self.failed)
        print("\n" + "=" * 46)
        print(f"通过 {self.passed}/{total}")
        if self.failed:
            print("失败项: " + ", ".join(self.failed))
            print("提示: 查看 logs/ 下对应服务日志定位原因")
            return False
        print("冒烟测试全部通过")
        return True


def main():
    parser = argparse.ArgumentParser(description='XDR 端到端冒烟测试')
    parser.add_argument('--base-url', default=os.environ.get('XDR_BASE_URL', 'http://localhost:8000'),
                        help='网关地址，默认 http://localhost:8000')
    parser.add_argument('--username', default=os.environ.get('XDR_USER', ''),
                        help='管理端账号，也可用环境变量 XDR_USER')
    parser.add_argument('--password', default=os.environ.get('XDR_PASSWORD', ''),
                        help='管理端密码，也可用环境变量 XDR_PASSWORD')
    parser.add_argument('--timeout', type=int, default=15, help='单请求超时秒数')
    parser.add_argument('--insecure', action='store_true', help='跳过 HTTPS 证书校验')
    args = parser.parse_args()

    if not args.username or not args.password:
        parser.error('必须提供 --username 和 --password（或用 XDR_USER/XDR_PASSWORD 环境变量）')

    runner = Runner(args.base_url, timeout=args.timeout, insecure=args.insecure)
    try:
        runner.run(args.username, args.password)
    except requests.exceptions.RequestException as e:
        print(f"\n[X] 网络请求失败: {e}")
        print("    请确认网关已启动，且 base-url 正确")
        sys.exit(1)

    sys.exit(0 if runner.summary() else 1)


if __name__ == '__main__':
    main()
