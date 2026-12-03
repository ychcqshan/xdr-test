#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
XDR 端到端冒烟测试（P0 测试底座 + P1 闭环回归）

覆盖主链路：
  1. 管理端登录（JWT）
  2. 未授权访问被拒绝（401）
  3. Agent 注册并换取 Agent JWT
  4. 心跳上报（资产自动注册/更新）
  5. 事件上报（BASELINE_DIFF，触发告警）
  6. 告警可检索
  7. 指令拉取与状态回执
  8. 基线闭环：导入 → 审核 → Agent 快照比对 → 偏差落库与统计
  9. 实时检测告警：ALERT 事件（命令命中）生成告警
 10. 升级包：上传 → 校验 → 灰度下发任务

用法：
  python scripts/smoke_e2e.py --username admin --password ******
  python scripts/smoke_e2e.py --base-url http://127.0.0.1:8000 --username admin --password ******

退出码：0 全部通过，1 存在失败项。
"""
import argparse
import io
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
        print("\n[1/10] 管理端登录")
        resp = self._call('POST', '/api/v1/auth/login',
                          json={'username': username, 'password': password})
        data = self._data(resp) or {}
        token = data.get('token') or data.get('accessToken') or ''
        self.user_token = token
        self.check('登录返回 200', resp.status_code == 200, f"HTTP {resp.status_code}")
        self.check('登录返回 JWT', bool(token), f"token 长度 {len(token)}")
        return bool(token)

    def step_unauthorized(self):
        print("\n[2/10] 未授权访问校验")
        resp = self._call('GET', '/api/v1/assets')
        self.check('无凭证访问资产接口被拒绝', resp.status_code in (401, 403),
                   f"HTTP {resp.status_code}")

        resp = self._call('GET', '/api/v1/assets', token=self.user_token)
        self.check('带管理端 JWT 可访问资产接口', resp.status_code == 200,
                   f"HTTP {resp.status_code}")

    def step_register(self):
        print("\n[3/10] Agent 注册")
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
        print("\n[4/10] 心跳与资产注册")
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

        resp = self._call('GET', '/api/v1/assets', token=self.user_token,
                          params={'page': 1, 'size': 200})
        text = resp.text or ''
        self.check('资产列表中可见该 Agent', self.agent_id in text,
                   f"HTTP {resp.status_code}")

    def step_event(self):
        print("\n[5/10] 事件上报与告警生成")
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
        print("\n[6/10] 告警可检索")
        resp = self._call('GET', '/api/v1/alerts', token=self.user_token,
                          params={'agentId': self.agent_id, 'page': 1, 'size': 20})
        data = self._data(resp) or {}
        records = data.get('records') if isinstance(data, dict) else None
        records = records or []
        self.alert_count = len(records)
        self.check('按 Agent 检索到告警', self.alert_count > 0,
                   f"告警数 {self.alert_count}")

    def step_commands(self):
        print("\n[7/10] 指令通道")
        resp = self._call('GET', f'/api/v1/policies/commands/pending/{self.agent_id}',
                          token=self.agent_token)
        self.check('Agent 可拉取待执行指令', resp.status_code == 200,
                   f"HTTP {resp.status_code}")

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

    def step_baseline(self):
        print("\n[8/10] 基线闭环（导入 → 审核 → Agent 比对 → 落库）")
        baseline_type = 'PROCESS'
        items = [
            {'name': 'smoke-a.exe', 'path': 'C:\\smoke\\a.exe'},
            {'name': 'smoke-b.exe', 'path': 'C:\\smoke\\b.exe'},
        ]

        resp = self._call('POST', f'/api/v1/baselines/{self.agent_id}/{baseline_type}/import',
                          token=self.user_token, json=items)
        self.check('导入基线成功', resp.status_code == 200, f"HTTP {resp.status_code}")

        resp = self._call('POST', f'/api/v1/baselines/{self.agent_id}/{baseline_type}/approve',
                          token=self.user_token)
        self.check('审核通过基线（ACTIVE）', resp.status_code == 200, f"HTTP {resp.status_code}")

        resp = self._call('GET', f'/api/v1/baselines/active/{self.agent_id}', token=self.agent_token)
        data = self._data(resp) or {}
        types = data.get('types') or {}
        self.check('Agent 可查询生效基线类型', baseline_type in types,
                   f"types={list(types.keys())}")

        # 当前状态：保留 a、缺失 b、新增一个临时目录下的可执行文件 → added=1 removed=1
        snapshot = [
            {'name': 'smoke-a.exe', 'path': 'C:\\smoke\\a.exe'},
            {'name': 'smoke-mal.exe', 'path': 'C:\\temp\\smoke-mal.exe'},
        ]
        resp = self._call('POST', f'/api/v1/baselines/snapshot/{self.agent_id}/{baseline_type}',
                          token=self.agent_token, json=snapshot)
        data = self._data(resp) or {}
        self.check('Agent 快照比对成功', resp.status_code == 200 and data.get('status') == 'OK',
                   f"totalDiff={data.get('totalDiff')} added={data.get('added')} "
                   f"removed={data.get('removed')}")
        self.check('比对识别新增与缺失', (data.get('added') or 0) >= 1 and (data.get('removed') or 0) >= 1,
                   f"added={data.get('added')} removed={data.get('removed')}")

        resp = self._call('GET', f'/api/v1/baselines/stats/{self.agent_id}', token=self.user_token)
        stats = self._data(resp) or {}
        self.check('基线统计返回真实偏差', (stats.get('recentViolations') or 0) > 0,
                   f"近7天偏差={stats.get('recentViolations')} 生效基线={stats.get('activeBaselines')}")

        resp = self._call('GET', f'/api/v1/baselines/diffs/{self.agent_id}', token=self.user_token,
                          params={'type': baseline_type, 'limit': 5})
        diffs = self._data(resp) or []
        self.check('可比对记录可查询', isinstance(diffs, list) and len(diffs) > 0,
                   f"记录数 {len(diffs) if isinstance(diffs, list) else 0}")

    def step_runtime_alert(self):
        print("\n[9/10] 实时检测告警（ALERT 事件）")
        event = {
            'agentId': self.agent_id,
            'eventType': 'ALERT',
            'priority': 'HIGH',
            'eventData': {
                'type': 'COMMAND_EXEC',
                'severity': 'HIGH',
                'rule_id': 'CMD-PS-ENCODED',
                'rule_name': 'PowerShell 编码命令',
                'mitre': 'T1059.001',
                'cmd': 'powershell.exe -enc SQBFAFgAIAAoAE4AZQB3AC0ATwBiAGoAZQBjAHQA',
                'process': 'C:\\Windows\\System32\\WindowsPowerShell\\v1.0\\powershell.exe',
                'user': 'smoke',
                'timestamp': time.strftime('%Y-%m-%dT%H:%M:%S'),
            },
        }
        resp = self._call('POST', '/api/v1/events', token=self.agent_token, json=event)
        self.check('ALERT 事件上报成功', resp.status_code == 200, f"HTTP {resp.status_code}")

        resp = self._call('GET', '/api/v1/alerts', token=self.user_token,
                          params={'agentId': self.agent_id, 'size': 50})
        data = self._data(resp) or {}
        records = data.get('records') or []
        hit = [r for r in records if '可疑命令执行' in str(r.get('title', ''))]
        self.check('实时检测生成告警', len(hit) > 0,
                   f"命中 {len(hit)} 条 / 共 {len(records)} 条")
        if hit:
            self.check('告警等级取自事件 severity', hit[0].get('level') == 'HIGH',
                       f"level={hit[0].get('level')}")

    def step_upgrade(self):
        print("\n[10/10] 升级包上传、校验与灰度下发")
        version = f"9.9.{int(time.time()) % 1000}"
        content = f"smoke-package-{uuid.uuid4().hex}".encode('utf-8')
        files = {'file': ('smoke-agent.zip', io.BytesIO(content), 'application/octet-stream')}
        data = {'version': version, 'platform': 'windows', 'arch': 'x86_64',
                'releaseNotes': 'smoke-test package'}

        resp = self._call('POST', '/api/v1/upgrades/packages/upload',
                          token=self.user_token, files=files, data=data)
        pkg = self._data(resp) or {}
        package_id = pkg.get('id') or ''
        self.check('升级包上传成功', resp.status_code == 200 and bool(package_id),
                   f"id={package_id[:8] if package_id else '-'} size={pkg.get('fileSize')}")
        self.check('上传时计算 SHA-256', bool(pkg.get('checksum')),
                   f"checksum={str(pkg.get('checksum'))[:16]}...")

        if not package_id:
            return

        resp = self._call('GET', f'/api/v1/upgrades/packages/{package_id}/verify',
                          token=self.user_token)
        verify = self._data(resp) or {}
        self.check('重新校验哈希一致', verify.get('match') is True,
                   f"exists={verify.get('exists')} match={verify.get('match')}")

        resp = self._call('POST', f'/api/v1/upgrades/packages/{package_id}/rollout',
                          token=self.user_token,
                          json={'agentIds': [self.agent_id], 'percent': 100})
        result = self._data(resp) or {}
        self.check('灰度下发创建任务', (result.get('created') or 0) >= 1,
                   f"created={result.get('created')} skipped={result.get('skipped')}")

        resp = self._call('GET', '/api/v1/upgrades/tasks', token=self.user_token,
                          params={'limit': 50})
        tasks = self._data(resp) or []
        hit = [t for t in tasks if t.get('agentId') == self.agent_id]
        self.check('任务列表可见新任务', len(hit) > 0, f"命中 {len(hit)} 条")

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
        self.step_baseline()
        self.step_runtime_alert()
        self.step_upgrade()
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
    parser.add_argument('--timeout', type=int, default=30, help='单请求超时秒数')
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
