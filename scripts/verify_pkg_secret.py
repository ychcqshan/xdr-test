# -*- coding: utf-8 -*-
"""校验探针包内 config.yaml 的注册凭证与服务端 .env 是否一致。

为什么需要这个脚本：
    凭据轮换过一轮之后，三个探针包如果没重打，包里还是旧密钥。
    这种问题在页面上完全看不出来 —— 包能下载、能安装、服务能起，
    只是注册时被服务端 401 拒绝，终端侧表现为「装上了但平台看不到」。
    靠肉眼比对前缀也不可靠：密钥长 48 位，前 8 位相同完全可能。

输出只打印前 8 位与长度，不输出完整密钥 —— 这个脚本会被贴进对话/日志。
"""
import argparse
import io
import os
import re
import sys
import zipfile

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ENV = os.path.join(ROOT, 'deploy', 'backend', '.env')
ZIPS = [
    os.path.join(ROOT, 'xdr-agent-go', 'dist', 'xdr-agent-linux.zip'),
    os.path.join(ROOT, 'xdr-agent', 'dist', 'xdr-agent-win.zip'),
    os.path.join(ROOT, 'xdr-agent', 'dist-win7', 'xdr-agent-win7.zip'),
]

# 允许空值的字段：打包时按设计写空，不算错误
CLEARED_FIELDS = ('agent_id',)

PATTERN = re.compile(r'^\s*enroll_secret:\s*(.*?)\s*$', re.M)


def read_env(path=None):
    values = {}
    with io.open(path or ENV, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith('#') or '=' not in line:
                continue
            k, v = line.split('=', 1)
            values[k.strip()] = v.strip()
    return values


def unquote(raw):
    if len(raw) >= 2 and raw[0] == raw[-1] and raw[0] in ('"', "'"):
        return raw[1:-1]
    return raw


def main():
    ap = argparse.ArgumentParser(description='校验探针包内注册凭证与服务端 .env 是否一致')
    ap.add_argument('--env', default=ENV, help='服务端 .env 路径（默认 deploy/backend/.env）')
    ap.add_argument('--zip', action='append', default=[],
                    help='要校验的 zip，可重复；不传则校验三个默认产物')
    args = ap.parse_args()

    env_path = args.env
    zips = args.zip or ZIPS

    if not os.path.exists(env_path):
        print('[-] 找不到 %s，请先运行 scripts/prepare_deploy_secrets.py' % env_path)
        return 2

    secret = read_env(env_path).get('XDR_ENROLL_SECRET', '')
    if not secret:
        print('[-] .env 里 XDR_ENROLL_SECRET 为空 —— 服务端 fail-closed，所有终端都会注册失败')
        return 2
    print('服务端 XDR_ENROLL_SECRET: 长度 %d，前 8 位 %s…' % (len(secret), secret[:8]))
    print()

    ok_all = True
    for path in zips:
        name = os.path.basename(path)
        if not os.path.exists(path):
            print('  FAIL  %-24s 包不存在' % name)
            ok_all = False
            continue
        text = zipfile.ZipFile(path).read('config.yaml').decode('utf-8')
        m = PATTERN.search(text)
        if not m:
            print('  FAIL  %-24s config.yaml 里没有 enroll_secret 字段' % name)
            ok_all = False
            continue
        val = unquote(m.group(1))
        same = (val == secret)
        ok_all = ok_all and same
        show = (val[:8] + '…') if val else '(空)'
        print('  %-5s %-24s 长度=%-3d %s' % ('OK' if same else 'FAIL', name, len(val), show))

    print()
    print('结论:', '一致，可以直接分发' if ok_all else '不一致，包内密钥与服务端不同，终端会注册失败')
    return 0 if ok_all else 1


if __name__ == '__main__':
    sys.exit(main())
