#!/usr/bin/env python3
"""一次性生成内网部署所需凭据，直接写入文件。

为什么用脚本而不是 openssl 手打
--------------------------------
密钥一旦出现在终端或命令历史里，就等于已经泄露了一次：对话记录、
shell history、CI 日志都可能留存。这个脚本的**全部输出都是脱敏的**
（只打印长度和前 4 位），真实值只存在于两个文件里：

  deploy/backend/.env                 compose 读取（.gitignore 已挡）
  artifacts/creds/enroll_secret.txt   打包脚本读取（.gitignore 已挡）

为什么必须在打包/部署前生成，不能到现场再生成
----------------------------------------------
探针包里的 config.yaml 要预填 enroll_secret，服务端 .env 要填同一个值。
两边必须**完全一致**，而这个一致性只能靠"同一个来源生成、同时写入"来保证。
到现场再生成意味着要么改 .env、要么改每个终端上的 config.yaml，
批量部署时必然出现个别终端漏改 —— 现象就是"这台机器装了但平台看不到"。

已存在时默认不覆盖
------------------
重复执行会覆盖密码，而 MySQL 的数据目录里已经用旧口令初始化过，
换了 .env 而没重建数据卷会导致容器起不来（Access denied）。
所以默认保留已有值；确需轮换用 --force。
"""
import argparse
import os
import secrets
import string
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
ENV_PATH = os.path.join(ROOT, 'deploy', 'backend', '.env')
SECRET_PATH = os.path.join(ROOT, 'artifacts', 'creds', 'enroll_secret.txt')

# 排除易混字符：口令要人手工敲（首次登录、运维复核），
# 0/O、1/l/I 打错的概率远高于被暴力破解的概率。
ALPHABET = ''.join(c for c in string.ascii_letters + string.digits if c not in '0O1lI')


def gen_password(n=28):
    return ''.join(secrets.choice(ALPHABET) for _ in range(n))


def mask(v):
    """脱敏显示：只留前 4 位用于人工核对是否同一份，不留可用信息。"""
    if not v:
        return '(空)'
    return v[:4] + '…' + '(共 %d 位)' % len(v)


def read_env(path):
    out = {}
    if not os.path.exists(path):
        return out
    with open(path, encoding='utf-8') as f:
        for line in f:
            line = line.strip()
            if not line or line.startswith('#') or '=' not in line:
                continue
            k, _, v = line.partition('=')
            out[k.strip()] = v.strip()
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--force', action='store_true',
                    help='已存在也重新生成（注意：MySQL 数据目录若已用旧口令初始化，需一并重建）')
    ap.add_argument('--mysql-password', default='',
                    help='指定 MySQL root 口令（默认随机生成）')
    args = ap.parse_args()

    old = read_env(ENV_PATH)
    keep = bool(old) and not args.force

    if keep:
        mysql_pw = args.mysql_password or old.get('MYSQL_ROOT_PASSWORD', '')
        jwt = old.get('JWT_SECRET', '')
        enroll = old.get('XDR_ENROLL_SECRET', '')
        print('[i] .env 已存在，保留现有凭据（如需轮换加 --force）')
    else:
        mysql_pw = args.mysql_password or gen_password()
        # JWT 用 base64url 风格的长随机串。长度给足是因为 HS256 的密钥熵
        # 直接等于 token 的不可伪造性 —— 默认值那种"可读字符串"等于公开密钥。
        jwt = secrets.token_urlsafe(48)
        # 48 位 hex = 24 字节熵，与文档里 openssl rand -hex 24 同规格。
        enroll = secrets.token_hex(24)

    # 密钥文件是打包脚本的输入，必须与 .env 里的完全一致
    os.makedirs(os.path.dirname(SECRET_PATH), exist_ok=True)
    with open(SECRET_PATH, 'w', encoding='utf-8', newline='\n') as f:
        f.write(enroll + '\n')

    env_text = '''# ==========================================================
# XDR 内网部署环境变量
# ----------------------------------------------------------
# 本文件由 scripts/prepare_deploy_secrets.py 生成，含真实凭据，
# 已被 .gitignore 挡住（本仓库是公开仓库，一旦提交等于公开密钥）。
#
# 修改后需 docker compose up -d 让容器重新读取；改 MYSQL_ROOT_PASSWORD
# 而数据目录已用旧口令初始化时，MySQL 会起不来（Access denied），
# 那种情况要么改回旧值，要么重建数据卷（会丢数据）。
# ==========================================================

# ---- MySQL ----
# 只给容器内部用（compose 里映射到宿主 3306/3307），不对公网暴露。
MYSQL_ROOT_PASSWORD={mysql}

# ---- JWT 签名密钥 ----
# 必须替换掉 compose 里的默认值。那个默认值
# "cyXdrPlatformSecretKeyForJWTTokenGeneration2026" 是写在代码库里的，
# 而本仓库是公开的 —— 使用默认值等于任何人都能伪造管理员 token。
JWT_SECRET={jwt}

# ---- 探针注册凭证 ----
# 探针包内 config.yaml 的 agent.enroll_secret 必须与这里完全一致。
# 留空 + XDR_ALLOW_UNAUTH_REGISTER=false（都是默认值）时，
# 所有探针注册会被拒绝，而终端侧只表现为"装上了但平台看不到"。
XDR_ENROLL_SECRET={enroll}
XDR_ALLOW_UNAUTH_REGISTER=false

# ---- 端口（宿主机侧）----
# 本机 3306 常被另一个 MySQL 占用，故映射到 3307。
# 全新服务器上可用 3306，改这里即可。
XDR_DB_PORT=3307
XDR_REDIS_PORT=6379

# ---- 大模型 ----
# 内网通常无外网出口，保持 false：智能问答会明确提示"未启用大模型"，
# 而不是转圈到超时。接入内网模型时改 true 并填下面三项，
# 或登录后在「系统设置 → 大模型配置」里填（页面配置优先）。
XDR_LLM_ENABLED=false
XDR_LLM_BASE_URL=
XDR_LLM_API_KEY=
XDR_LLM_MODEL=

# ---- 主动研判 ----
# 开机自动调 LLM 会在没配 key 时刷满错误日志，默认关。
XDR_TRIAGE_ENABLED=false
'''.format(mysql=mysql_pw, jwt=jwt, enroll=enroll)

    os.makedirs(os.path.dirname(ENV_PATH), exist_ok=True)
    with open(ENV_PATH, 'w', encoding='utf-8', newline='\n') as f:
        f.write(env_text)

    print()
    print('已写入（以下均为脱敏显示，真实值只在文件里）:')
    print('  %s' % ENV_PATH)
    print('    MYSQL_ROOT_PASSWORD  %s' % mask(mysql_pw))
    print('    JWT_SECRET           %s' % mask(jwt))
    print('    XDR_ENROLL_SECRET    %s' % mask(enroll))
    print('  %s' % SECRET_PATH)
    print('    enroll_secret        %s' % mask(enroll))
    print()
    print('下一步：用同一个密钥重新打包探针，使包内 config.yaml 预填该值')
    print('  python xdr-agent-go/build_release.py --server-url <服务器地址> '
          '--secret-file artifacts/creds/enroll_secret.txt')
    print('  python xdr-agent/build_release.py --variant win10 --server-url <服务器地址> '
          '--secret-file artifacts/creds/enroll_secret.txt')
    return 0


if __name__ == '__main__':
    sys.exit(main())
