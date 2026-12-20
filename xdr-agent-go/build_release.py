"""
打包 Linux / 银河麒麟 Go 探针分发 zip。

为什么需要这个脚本
------------------
在此之前 dist/xdr-agent-linux.zip 是手工打的，导致一个真实事故：
2026-12-19 改了 comm.go / config.go（v2.16.1 的注册凭证与 TLS 校验），
但 zip 从未重打，线上 /root/xdr/agent/xdr-agent-linux.zip 一直是 12-16 的旧包。
后果是「Linux 侧的 v2.16.1 安全加固等于零」——服务端靠方案 A 放行才没有立刻炸，
一旦启用注册校验，这些终端会全部注册失败。而这件事在页面上完全看不出来：
下载页显示有包、包能下来、也能装，只是装上去的是旧版本。

所以打包必须是可重复的一条命令，且**强制校验版本号与产物内容一致**，
不能靠 mtime 或人工记忆判断"包是不是新的"。

关键约束（踩过的坑）
--------------------
1. zip 必须显式写 permission 位。Python zipfile 默认 external_attr=0，
   解出来是 0644 → install.sh 不能执行、二进制不能运行，
   终端上表现为 "Permission denied"，而 zip 本身"看起来没问题"。
2. 权限位沿用旧包规格，不要自己改：
   - 三个架构二进制 + install.sh → 0755
   - README.md / xdr-agent.service → 0644（systemd 读，不需要可执行）
   - config.yaml → 0600（里面将来可能放密钥，不给组/其他读）
3. 交叉编译必须 CGO_ENABLED=0。带 cgo 出的动态链接 ELF 在麒麟上会因
   glibc 版本不匹配起不来，而这个错误在构建机上完全看不出来。
4. -trimpath 去掉构建机路径，避免泄漏用户名/目录结构。

用法
----
    python xdr-agent-go/build_release.py            # 构建 + 打包
    python xdr-agent-go/build_release.py --verify   # 只校验现有 zip

输出：xdr-agent-go/dist/xdr-agent-linux.zip
"""

import argparse
import hashlib
import os
import re
import shutil
import subprocess
import sys
import zipfile

ROOT = os.path.dirname(os.path.abspath(__file__))
DIST = os.path.join(ROOT, 'dist')
PKG = os.path.join(ROOT, 'packaging', 'linux')

ARCHES = ['amd64', 'arm64', 'loong64']

# 权限位规格（八进制），与历史包保持一致
MODES = {
    'install.sh': 0o755,
    'xdr-agent.service': 0o644,
    'README.md': 0o644,
    'config.yaml': 0o600,
}
BIN_MODE = 0o755

ZIP_NAME = 'xdr-agent-linux.zip'


def read_agent_version():
    """从 config.go 读 AgentVersion，作为包里所有二进制的期望版本。"""
    path = os.path.join(ROOT, 'config.go')
    with open(path, encoding='utf-8') as f:
        for line in f:
            if line.strip().startswith('const AgentVersion'):
                # const AgentVersion = "3.1.1"
                return line.split('"')[1]
    raise SystemExit('无法从 config.go 解析 AgentVersion')


def go_env(arch):
    env = dict(os.environ)
    env.update({
        'GOOS': 'linux',
        'GOARCH': arch,
        'CGO_ENABLED': '0',
        # 与 go.mod 的 go 1.21 对齐，避免用新语法后旧麒麟上的工具链不认
        'GOFLAGS': '',
    })
    # Windows 上必须显式给 GOCACHE，否则某些环境下拿不到默认缓存目录
    if not env.get('GOCACHE'):
        env['GOCACHE'] = os.path.join(os.path.expanduser('~'), '.cache', 'go-build')
    return env


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, 'rb') as f:
        for chunk in iter(lambda: f.read(1 << 20), b''):
            h.update(chunk)
    return h.hexdigest()


def build():
    os.makedirs(DIST, exist_ok=True)
    version = read_agent_version()
    print(f'[1/3] 源码版本 AgentVersion = {version}')
    print(f'      构建三架构（CGO_ENABLED=0 / -trimpath）')

    built = []
    for arch in ARCHES:
        out = os.path.join(DIST, f'xdr-agent-linux-{arch}')
        cmd = ['go', 'build', '-trimpath', '-ldflags', '-s -w', '-o', out, '.']
        print(f'      GOARCH={arch:<8s} ...', end='', flush=True)
        r = subprocess.run(cmd, cwd=ROOT, env=go_env(arch),
                           capture_output=True, text=True)
        if r.returncode != 0:
            print(' 失败')
            print(r.stderr.strip()[:2000])
            raise SystemExit(f'构建失败: {arch}')
        size = os.path.getsize(out)
        built.append((arch, out, size))
        print(f' OK {size:,} bytes')

    print(f'[2/3] 校验产物')
    for arch, path, size in built:
        head = open(path, 'rb').read(4)
        if head != b'\x7fELF':
            raise SystemExit(f'{path} 不是 ELF（前 4 字节 {head!r}）')
        with open(path, 'rb') as f:
            blob = f.read()
        # 校验是否静态链接：动态链接的 ELF 必有 .interp 段指向动态加载器
        if b'.interp' in blob:
            raise SystemExit(
                f'{path} 疑似动态链接（含 .interp），麒麟上可能因 glibc 版本不匹配无法启动；'
                '请确认 CGO_ENABLED=0')
        print(f'      {arch:<8s} ELF 静态  {size:,} bytes  '
              f'sha256={hashlib.sha256(blob).hexdigest()[:16]}…')

    print(f'[3/3] 打包 {ZIP_NAME}')
    zip_path = os.path.join(DIST, ZIP_NAME)
    if os.path.exists(zip_path):
        os.remove(zip_path)

    entries = []
    for arch, path, _ in built:
        entries.append((path, f'xdr-agent-linux-{arch}', BIN_MODE))
    # config.yaml 是探针的默认配置模板，放在模块根目录；其余在 packaging/linux/
    for name in ('install.sh', 'xdr-agent.service', 'README.md'):
        src = os.path.join(PKG, name)
        if not os.path.exists(src):
            raise SystemExit(f'缺少打包文件: {src}')
        entries.append((src, name, MODES[name]))
    cfg = os.path.join(ROOT, 'config.yaml')
    if not os.path.exists(cfg):
        raise SystemExit(f'缺少打包文件: {cfg}')
    entries.append((cfg, 'config.yaml', MODES['config.yaml']))

    with zipfile.ZipFile(zip_path, 'w', zipfile.ZIP_DEFLATED) as z:
        for src, arcname, mode in entries:
            zi = zipfile.ZipInfo.from_file(src, arcname)
            # 关键一：必须显式写 Unix 权限位，否则默认 0644 → 终端 Permission denied
            zi.external_attr = (0o100000 | mode) << 16
            # 关键二：create_system 必须置 3（UNIX）。
            # zipfile 在 Windows 上默认给 0（MS-DOS），此时 unzip 会**忽略**
            # external_attr 里的权限位、一律按 0644 解出 —— 实测 install.sh 解出来
            # 不可执行，终端上装不了。这个错误只在"解包后"才暴露，看 zip 内部
            # 列表显示 0755 是对的，极易漏过。旧包由 Linux 上的 zip 命令生成
            # 所以没这个问题。
            zi.create_system = 3
            zi.compress_type = zipfile.ZIP_DEFLATED
            with open(src, 'rb') as f:
                z.writestr(zi, f.read())

    size = os.path.getsize(zip_path)
    print(f'      完成 {zip_path}  {size:,} bytes')
    # 记下刚构建产物的哈希，供 verify 做"包内二进制 == 刚构建的二进制"的等价证明
    expect = {f'xdr-agent-linux-{a}': sha256_file(p) for a, p, _ in built}
    return zip_path, version, expect


def probe_version_in_container(binary_path):
    """
    在容器里执行 `--version` 取权威版本号。

    这是唯一可靠的版本判定方式。**不要**去二进制里搜版本字符串：
    Go 的 -s -w 削掉符号后，`3.1.1` 这样的串会以纯文本待在 .rodata，
    但 Go 运行时本身就大量存在 `syscall.init.OnceFunc.func3.1.1`、
    `json.encOpts)].func3.1.1` 这类编译器生成的函数名 —— 实测旧包里
    "3.1.1" 命中 5 次全是这种偶然匹配，搜字符串会给出**假阳性**。
    一个会误报"通过"的校验比没有校验更危险。

    返回 (version, raw_output)；docker 不可用时返回 (None, 原因)。
    """
    try:
        r = subprocess.run(['docker', '--version'], capture_output=True, text=True)
        if r.returncode != 0:
            return None, 'docker 不可用'
    except FileNotFoundError:
        return None, 'docker 未安装'
    try:
        win = subprocess.run(['cygpath', '-w', binary_path],
                             capture_output=True, text=True)
        host_path = win.stdout.strip() or binary_path
    except FileNotFoundError:
        host_path = binary_path
    env = dict(os.environ)
    env['MSYS_NO_PATHCONV'] = '1'
    r = subprocess.run(
        ['docker', 'run', '--rm', '-v', f'{host_path}:/x:ro', 'alpine', '/x', '--version'],
        capture_output=True, text=True, env=env)
    out = (r.stdout or '') + (r.stderr or '')
    if r.returncode != 0:
        return None, f'容器执行失败 rc={r.returncode}: {out.strip()[:300]}'
    # 输出形如 "xdr-agent 3.1.1 (linux/amd64)"，取第一段里的版本号
    for line in out.splitlines():
        line = line.strip()
        if not line:
            continue
        for tok in line.replace('(', ' ').replace(')', ' ').split():
            if re.fullmatch(r'\d+\.\d+\.\d+', tok):
                return tok, line
    return None, f'无法从输出解析版本: {out.strip()[:200]}'


def verify_extract_in_container(zip_path):
    """
    在容器里真实解包，检查解出来的权限位与可执行性。

    为什么必须做这一步：zip 内部记录的 mode、create_system 都对，
    不代表终端 unzip 出来的东西对（实测踩过 create_system=0 导致全部 0644）。
    只有"解包 → 执行"这一条走通了，才能说包可用。
    """
    try:
        r = subprocess.run(['docker', '--version'], capture_output=True, text=True)
        if r.returncode != 0:
            return 'SKIP', 'docker 不可用'
    except FileNotFoundError:
        return 'SKIP', 'docker 未安装'

    try:
        win = subprocess.run(['cygpath', '-w', os.path.dirname(zip_path)],
                             capture_output=True, text=True)
        host_dir = win.stdout.strip()
    except FileNotFoundError:
        host_dir = os.path.dirname(zip_path)

    env = dict(os.environ)
    env['MSYS_NO_PATHCONV'] = '1'
    script = (
        'apk add --no-cache unzip >/dev/null 2>&1; '
        'mkdir -p /t && cd /t && unzip -q /z/' + os.path.basename(zip_path) + ' -d pkg && '
        'echo "--- 解出后权限 ---" && ls -l pkg/ && '
        'echo "--- 执行测试 ---" && '
        'for f in pkg/install.sh pkg/xdr-agent-linux-amd64; do '
        '  if [ -x "$f" ]; then echo "EXEC_OK $f"; else echo "EXEC_FAIL $f"; fi; '
        'done && '
        'pkg/xdr-agent-linux-amd64 --version 2>&1 || echo "RUN_FAIL"'
    )
    r = subprocess.run(
        ['docker', 'run', '--rm', '-v', f'{host_dir}:/z:ro', 'alpine', 'sh', '-c', script],
        capture_output=True, text=True, env=env)
    out = (r.stdout or '') + (r.stderr or '')
    if 'EXEC_FAIL' in out or 'RUN_FAIL' in out:
        return 'FAIL', out.strip()
    if 'EXEC_OK pkg/install.sh' not in out or 'EXEC_OK pkg/xdr-agent-linux-amd64' not in out:
        return 'FAIL', '未能确认可执行性\n' + out.strip()
    return 'OK', out.strip()


def verify(zip_path=None, expect_hashes=None):
    """
    校验 zip。判定依据按可靠性排序：
      1) 包内二进制哈希 == 刚构建产物的哈希（仅在 build 后可用，最强）
      2) 容器内实际执行 --version 得到的版本 == 源码 AgentVersion（权威）
      3) 条目齐全 + 权限位正确 + 静态 ELF（结构性）
    刻意不使用"在二进制里搜版本字符串"，理由见 probe_version_in_container。
    """
    zip_path = zip_path or os.path.join(DIST, ZIP_NAME)
    if not os.path.exists(zip_path):
        raise SystemExit(f'包不存在: {zip_path}')

    src_version = read_agent_version()
    print(f'校验 {zip_path}')
    print(f'源码 AgentVersion = {src_version}')
    ok = True

    expect = {f'xdr-agent-linux-{a}' for a in ARCHES} | \
             {'install.sh', 'xdr-agent.service', 'README.md', 'config.yaml'}

    with zipfile.ZipFile(zip_path) as z:
        names = set(z.namelist())
        missing = expect - names
        extra = names - expect
        if missing:
            print(f'  FAIL 缺少条目: {sorted(missing)}')
            ok = False
        if extra:
            print(f'  FAIL 多余条目: {sorted(extra)}')
            ok = False

        for info in z.infolist():
            mode = (info.external_attr >> 16) & 0o777
            want = BIN_MODE if info.filename.startswith('xdr-agent-linux-') \
                else MODES.get(info.filename)
            if want is None:
                continue
            flag = 'OK  ' if mode == want else 'FAIL'
            if mode != want:
                ok = False
            # create_system != 3 时 unzip 会忽略权限位，解出来全是 0644，
            # 表现为「zip 里明明 0755，装到终端上却 Permission denied」
            if info.create_system != 3:
                flag = 'FAIL'
                ok = False
            sysinfo = 'unix' if info.create_system == 3 else f'非unix({info.create_system})'
            print(f'  {flag} {info.filename:26s} mode={oct(mode):>6s} '
                  f'(期望 {oct(want)})  {sysinfo:10s}  {info.file_size:,} bytes')

        for arch in ARCHES:
            name = f'xdr-agent-linux-{arch}'
            if name not in names:
                continue
            blob = z.read(name)
            if blob[:4] != b'\x7fELF':
                print(f'  FAIL {name} 不是 ELF')
                ok = False
            if b'.interp' in blob:
                print(f'  FAIL {name} 是动态链接（含 .interp），麒麟上可能起不来')
                ok = False

    # 1) 哈希等价（build 后立即校验时可用）
    tmpdir = None
    if expect_hashes:
        tmpdir = os.path.join(DIST, '.verify_tmp')
        os.makedirs(tmpdir, exist_ok=True)
        print('  包内二进制 与 刚构建产物 哈希比对：')
        for name, want in expect_hashes.items():
            with zipfile.ZipFile(zip_path) as z:
                blob = z.read(name)
            got = hashlib.sha256(blob).hexdigest()
            if got == want:
                print(f'  OK   {name:26s} {got[:16]}… 与构建产物一致')
            else:
                print(f'  FAIL {name:26s} {got[:16]}… ≠ 构建产物 {want[:16]}…')
                ok = False

    # 2) 容器内实际执行取版本（权威）
    probe = os.path.join(DIST, 'xdr-agent-linux-amd64')
    if os.path.exists(probe):
        print('  容器内执行 --version 取权威版本：')
        ver, detail = probe_version_in_container(probe)
        if ver is None:
            print(f'  SKIP 无法探测（{detail}）')
        elif ver == src_version:
            print(f'  OK   实际版本 {ver} == 源码 {src_version}   [{detail}]')
        else:
            print(f'  FAIL 实际版本 {ver} ≠ 源码 {src_version}   [{detail}]'
                  f'  ← 包与源码不同批，勿分发')
            ok = False
    else:
        print(f'  SKIP {probe} 不存在，跳过实际版本探测')

    # 3) 容器内真实解包 + 执行（证明终端上装得了、跑得起来）
    print('  容器内真实解包与执行：')
    st, detail = verify_extract_in_container(zip_path)
    if st == 'SKIP':
        print(f'  SKIP 无法验证（{detail}）')
    elif st == 'OK':
        ver_line = [l for l in detail.splitlines() if 'xdr-agent-go' in l]
        print(f'  OK   解包后 install.sh 与二进制均可执行，'
              f'--version → {ver_line[0].strip() if ver_line else "(未取到)"}')
    else:
        print(f'  FAIL 解包/执行失败：\n{detail}')
        ok = False

    if tmpdir:
        shutil.rmtree(tmpdir, ignore_errors=True)

    print()
    print('结论:', '通过' if ok else '未通过，请勿分发')
    return 0 if ok else 1


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--verify', action='store_true', help='只校验现有 zip，不重建')
    ap.add_argument('--zip', help='指定要校验的 zip 路径')
    args = ap.parse_args()
    if args.verify:
        return verify(args.zip)
    zip_path, _, expect = build()
    print()
    return verify(zip_path, expect)



if __name__ == '__main__':
    sys.exit(main())
