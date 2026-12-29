# -*- coding: utf-8 -*-
"""校验探针包内 config.yaml 的注册凭证与服务端 .env 是否一致。

为什么需要这个脚本：
    凭据轮换过一轮之后，三个探针包如果没重打，包里还是旧密钥。
    这种问题在页面上完全看不出来 —— 包能下载、能安装、服务能起，
    只是注册时被服务端 401 拒绝，终端侧表现为「装上了但平台看不到」。
    靠肉眼比对前缀也不可靠：密钥长 48 位，前 8 位相同完全可能。

    同一个道理也适用于 server_url：包内写 127.0.0.1 时，终端装上去只连自己，
    现象与密钥错误完全一样（装上了但平台看不到），所以两项都要比。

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
URL_PATTERN = re.compile(r'^\s*server_url:\s*(.*?)\s*$', re.M)

# 占位地址：打包时用来占位、交付前必须替换成真实服务器地址。
# .invalid 是 RFC 2606 保留的顶级域，保证永不解析 —— 占位包即使被误装到
# 终端上也不会连到某台真实主机，只会连接失败，比 127.0.0.1 更安全
# （127.0.0.1 会连终端自己，若终端上恰好也跑了平台，就会静默连错）。
PLACEHOLDER_HOSTS = ('change-me.invalid', 'xdr-server', 'example.invalid')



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


def is_placeholder(url):
    low = (url or '').lower()
    return any(h in low for h in PLACEHOLDER_HOSTS)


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
    expect_url = read_env(env_path).get('XDR_SERVER_URL', '')
    if not expect_url:
        print('[!] .env 里没有 XDR_SERVER_URL，跳过地址比对（只比密钥）')
    print('服务端 XDR_ENROLL_SECRET: 长度 %d，前 8 位 %s…' % (len(secret), secret[:8]))
    if expect_url:
        print('服务端 XDR_SERVER_URL  : %s' % expect_url)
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

        # 地址同样必须一致：写 127.0.0.1 的包装到终端上连的是它自己
        url = ''
        mu = URL_PATTERN.search(text)
        if mu:
            url = unquote(mu.group(1))
        url_ok = True
        if expect_url:
            url_ok = (url == expect_url)
        same = same and url_ok

        ok_all = ok_all and same
        show = (val[:8] + '…') if val else '(空)'
        print('  %-5s %-24s 密钥长度=%-3d %s  地址=%s'
              % ('OK' if same else 'FAIL', name, len(val), show, url or '(未配置)'))

    print()
    if ok_all:
        # 密钥一致但地址是占位符：不能报"可以直接分发"，否则等于默认放过一个
        # 装上去必然连不上的包。这里给"通过但需替换"的中间态。
        urls = set()
        for path in zips:
            if not os.path.exists(path):
                continue
            text = zipfile.ZipFile(path).read('config.yaml').decode('utf-8')
            mu = URL_PATTERN.search(text)
            if mu:
                urls.add(unquote(mu.group(1)))
        if any(is_placeholder(u) for u in urls):
            print('结论: 密钥一致，但地址是占位值 %s' % ', '.join(sorted(urls)))
            print('      包内密钥正确、可以直接装；但这个地址解析不了，终端会注册失败。')
            print('      交付前必须用真实地址重打：')
            print('        python scripts/prepare_deploy_secrets.py --server-url http://<服务器IP>:8000')
            print('        python scripts/build_agents.py')
            return 0
        print('结论: 密钥与地址均一致，可以直接分发')
        return 0
    print('结论: 包内配置与服务端 .env 不一致 —— 装上去的终端会「装上了但平台看不到」。')
    print('      请执行 python scripts/build_agents.py 重打，别手工改包内 config.yaml。')
    return 1


if __name__ == '__main__':
    sys.exit(main())
