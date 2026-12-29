#!/usr/bin/env python3
"""从 deploy/backend/.env 读凭据与地址，一次性重打三个探针包。

为什么不让调用方自己拼命令
--------------------------
以前是两条命令，各带 --server-url 和 --secret-file。这有两个漏法：
  1. 改了 .env 里的地址/密钥，忘了重打其中一个包；
  2. 三个包里有两个改了、一个没改。
两者都会让那批终端注册失败，而终端侧只显示"装上了但平台看不到"。
这里把「读 .env → 打包 → 回读校验」串成一条，且最后一定做一致性校验。

--verify 只做校验，不重建：用于部署前最后确认产物与 .env 一致。
"""
import argparse
import os
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ENV = os.path.join(ROOT, 'deploy', 'backend', '.env')
SECRET_FILE = os.path.join(ROOT, 'artifacts', 'creds', 'enroll_secret.txt')

GO_PACKER = os.path.join(ROOT, 'xdr-agent-go', 'build_release.py')
WIN_PACKER = os.path.join(ROOT, 'xdr-agent', 'build_release.py')
VERIFIER = os.path.join(ROOT, 'scripts', 'verify_pkg_secret.py')

WIN_VARIANTS = ['win10', 'win7']

# 与 verify_pkg_secret.py 保持一致：这些域名是占位符，不是真实服务器地址
PLACEHOLDER_HOSTS = ('change-me.invalid', 'xdr-server', 'example.invalid')


def read_env(path):
    out = {}
    with open(path, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith('#') or '=' not in line:
                continue
            k, v = line.split('=', 1)
            out[k.strip()] = v.strip()
    return out


def run(cmd):
    print('\n$ ' + ' '.join(os.path.basename(c) if i < 2 else c
                            for i, c in enumerate(cmd)))
    r = subprocess.run(cmd, cwd=ROOT)
    return r.returncode


def main():
    ap = argparse.ArgumentParser(description='用 .env 里的凭据与地址重打全部探针包')
    ap.add_argument('--verify', action='store_true', help='只校验现有包，不重建')
    ap.add_argument('--only', default='', help='只打某个：linux / win10 / win7')
    args = ap.parse_args()

    if not os.path.exists(ENV):
        print('[-] 找不到 %s' % ENV)
        print('    先运行: python scripts/prepare_deploy_secrets.py')
        return 2

    env = read_env(ENV)
    secret = env.get('XDR_ENROLL_SECRET', '')
    server_url = env.get('XDR_SERVER_URL', '')

    # 这两项任一为空，打出来的包都会注册失败或连不上，必须在动手前拦住
    problems = []
    if not secret:
        problems.append('XDR_ENROLL_SECRET 为空 —— 服务端 fail-closed，所有终端注册都会被拒')
    if not server_url:
        problems.append('XDR_SERVER_URL 为空 —— 探针不知道连哪台服务器')
    if problems:
        print('[-] .env 尚未准备好，先修这些：')
        for p in problems:
            print('    - ' + p)
        return 2

    # 占位地址与 127.0.0.1 区别对待：
    #   127.0.0.1 会连终端自己 —— 若终端上恰好也跑了平台，就是静默连错环境，必须拦。
    #   .invalid 域名保证不解析 —— 只会连接失败，适合"先按占位打包、交付前替换"。
    placeholder = any(h in server_url.lower() for h in PLACEHOLDER_HOSTS)
    if placeholder:
        print('[!] 地址是占位值 %s —— 打出的包能装但不注册，交付前必须用真实地址重打' % server_url)
    elif '127.0.0.1' in server_url or 'localhost' in server_url:
        print('[-] XDR_SERVER_URL 是 %s —— 终端装上去只会连自己，' % server_url)
        print('    改成终端能访问到的服务器地址，或先用占位值 http://change-me.invalid:8000 打包')
        return 2
    if len(secret) < 16:
        print('[!] 警告：密钥只有 %d 位，服务端会告警（短密钥可被字典枚举）' % len(secret))

    print('[i] 服务器地址: %s' % server_url)
    print('[i] 注册密钥  : 长度 %d，前 8 位 %s…' % (len(secret), secret[:8]))

    if not args.verify:
        # 密钥落一份到 artifacts/creds/（打包脚本从文件读，不进 shell 历史）
        os.makedirs(os.path.dirname(SECRET_FILE), exist_ok=True)
        with open(SECRET_FILE, 'w', encoding='utf-8', newline='\n') as f:
            f.write(secret + '\n')

        only = args.only.strip()
        steps = []
        if not only or only == 'linux':
            steps.append([sys.executable, GO_PACKER,
                          '--server-url', server_url,
                          '--secret-file', SECRET_FILE])
        for v in WIN_VARIANTS:
            if not only or only == v:
                steps.append([sys.executable, WIN_PACKER,
                              '--variant', v,
                              '--server-url', server_url,
                              '--secret-file', SECRET_FILE])

        for cmd in steps:
            rc = run(cmd)
            if rc != 0:
                print('\n[-] 打包失败（退出码 %d），后续包未生成' % rc)
                return rc

    print('\n' + '=' * 60)
    print('一致性校验（服务端 .env ←→ 包内 config.yaml）')
    print('=' * 60)
    return run([sys.executable, VERIFIER])


if __name__ == '__main__':
    sys.exit(main())
