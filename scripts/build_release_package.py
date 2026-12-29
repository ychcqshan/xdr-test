#!/usr/bin/env python3
# ==========================================================
# 构建物理隔离部署包的镜像与目录
# ----------------------------------------------------------
# 做的事情（按依赖顺序）：
#   1. 校验九个服务 JAR 都在，且含 Main-Class（否则镜像起来必报
#      "no main manifest attribute"）
#   2. 用 deploy/release/Dockerfile.backend 逐个构建 xdr/*:版本
#   3. 用 Dockerfile.frontend 构建前端镜像
#   4. 确认三个基础镜像本地存在（tag 必须与 compose 完全一致）
#   5. docker save 出两个 tar
#   6. 组装 build/release/ 交付目录
#
# 为什么不写在 deploy.sh 里：deploy.sh 是给内网现场用的运行时脚本，
# 不能依赖 Python（内网没有）。构建是出网侧（本机）的事，两者受众不同。
#
# 用法：
#   python scripts/build_release_package.py                 # 全流程
#   python scripts/build_release_package.py --skip-images   # 只重组装目录
# ==========================================================
import argparse
import os
import shutil
import subprocess
import sys
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent

VERSION = "2.20.0"
RELEASE_DIR = ROOT / "build" / "release"
DEPLOY_SRC = ROOT / "deploy" / "release"

SERVICES = [
    "api-gateway",
    "auth-service",
    "asset-service",
    "baseline-service",
    "threat-service",
    "policy-service",
    "upgrade-service",
    "compliance-service",
    "insight-service",
]

# 基础镜像的 tag 必须与 docker-compose.yml 里逐字一致。
# 实测踩过：本机只有 redis:7-alpine，compose 写的是 redis:7.0-alpine，
# docker save 直接报 "No such image"，而这条报错指向的是 save 命令，
# 完全不像"compose 里写错了一个字符"。
BASE_IMAGES = ["mysql:8.0", "redis:7.0-alpine", "nginx:1.27-alpine"]

RED = "\033[31m"
GREEN = "\033[32m"
YELLOW = "\033[33m"
CYAN = "\033[36m"
NC = "\033[0m"


def ok(msg):
    print(f"{GREEN}[+]{NC} {msg}")


def warn(msg):
    print(f"{YELLOW}[!]{NC} {msg}")


def err(msg):
    print(f"{RED}[x]{NC} {msg}", file=sys.stderr)


def step(msg):
    print(f"\n{CYAN}==> {msg}{NC}")


def run(cmd, **kw):
    """执行命令，失败时把输出带出来（否则只剩一句 'exit 1'，无法排查）。"""
    r = subprocess.run(cmd, capture_output=True, text=True, **kw)
    if r.returncode != 0:
        err(f"命令失败: {' '.join(str(c) for c in cmd)}")
        if r.stdout.strip():
            print(r.stdout[-3000:])
        if r.stderr.strip():
            print(r.stderr[-3000:], file=sys.stderr)
        raise SystemExit(1)
    return r.stdout


def check_jars():
    step("校验服务 JAR")
    missing = []
    for svc in SERVICES:
        jar = ROOT / "xdr-server" / svc / "target" / f"{svc}-1.0.0-SNAPSHOT.jar"
        if not jar.is_file():
            missing.append(str(jar.relative_to(ROOT)))
            continue
        # 有 JAR 不等于能启动：必须确认 MANIFEST 里 Main-Class 存在。
        # 缺它的 JAR 起来只报 "no main manifest attribute, in app.jar"，
        # 而且九个服务一模一样，看不出是打包方式的问题。
        with zipfile.ZipFile(jar) as z:
            try:
                mf = z.read("META-INF/MANIFEST.MF").decode("utf-8", "replace")
            except KeyError:
                err(f"{svc}: JAR 内无 MANIFEST.MF")
                raise SystemExit(1)
        if "Main-Class:" not in mf:
            err(f"{svc}: MANIFEST 无 Main-Class，镜像起不来")
            raise SystemExit(1)
        ok(f"{svc}  {jar.stat().st_size / 1024 / 1024:.0f}MB")
    if missing:
        err("缺少以下 JAR，先执行 Maven 打包：")
        for m in missing:
            err(f"  {m}")
        raise SystemExit(1)


def build_backend_images():
    step("构建后端镜像")
    dockerfile = DEPLOY_SRC / "Dockerfile.backend"
    if not dockerfile.is_file():
        err(f"找不到 {dockerfile}")
        raise SystemExit(1)

    # 用临时目录作构建上下文：把 JAR 复制成 app.jar，
    # Dockerfile 里只认 app.jar 这个名字，九个服务共用一份 Dockerfile。
    tmp = ROOT / "build" / ".ctx"
    tmp.mkdir(parents=True, exist_ok=True)
    for svc in SERVICES:
        jar = ROOT / "xdr-server" / svc / "target" / f"{svc}-1.0.0-SNAPSHOT.jar"
        shutil.copy2(jar, tmp / "app.jar")
        shutil.copy2(dockerfile, tmp / "Dockerfile")
        tag = f"xdr/{svc}:{VERSION}"
        print(f"    构建 {tag} ...", end="", flush=True)
        run(["docker", "build", "-q", "-t", tag, str(tmp)])
        print(f"{GREEN}完成{NC}")
    shutil.rmtree(tmp, ignore_errors=True)


def build_frontend_image():
    step("构建前端镜像")
    dist = ROOT / "xdr-frontend" / "dist"
    if not (dist / "index.html").is_file():
        err(f"前端产物不存在：{dist}/index.html，先执行 npm run build")
        raise SystemExit(1)

    tmp = ROOT / "build" / ".ctx-fe"
    if tmp.exists():
        shutil.rmtree(tmp)
    tmp.mkdir(parents=True)
    shutil.copytree(dist, tmp / "html")
    shutil.copy2(DEPLOY_SRC / "nginx.conf", tmp / "nginx.conf")
    # 50x.html 由 error_page 引用，缺了会给用户一个 nginx 默认白页
    shutil.copy2(DEPLOY_SRC / "50x.html", tmp / "html" / "50x.html")
    shutil.copy2(DEPLOY_SRC / "Dockerfile.frontend", tmp / "Dockerfile")

    print(f"    构建 xdr/frontend:{VERSION} ...", end="", flush=True)
    run(["docker", "build", "-q", "-t", f"xdr/frontend:{VERSION}", str(tmp)])
    print(f"{GREEN}完成{NC}")
    shutil.rmtree(tmp, ignore_errors=True)


def check_base_images():
    step("校验基础镜像")
    for img in BASE_IMAGES:
        r = subprocess.run(
            ["docker", "image", "inspect", img], capture_output=True, text=True
        )
        if r.returncode != 0:
            err(f"本地缺少 {img}")
            err(f"  出网机器上先 docker pull {img}，否则 docker save 会中断")
            err("  注意 tag 必须与 docker-compose.yml 完全一致（差一个字符都不行）")
            raise SystemExit(1)
        ok(img)


def save_images():
    step("导出镜像")
    img_dir = RELEASE_DIR / "images"
    img_dir.mkdir(parents=True, exist_ok=True)

    xdr_imgs = [f"xdr/{s}:{VERSION}" for s in SERVICES] + [f"xdr/frontend:{VERSION}"]
    targets = [
        (img_dir / f"base-images-{VERSION}.tar", BASE_IMAGES),
        (img_dir / f"xdr-images-{VERSION}.tar", xdr_imgs),
    ]
    for out, imgs in targets:
        print(f"    导出 {out.name}（{len(imgs)} 个镜像）...", end="", flush=True)
        run(["docker", "save", "-o", str(out)] + imgs)
        print(f"{GREEN}{out.stat().st_size / 1024 / 1024:.0f}MB{NC}")


def assemble_release():
    step("组装交付目录")
    RELEASE_DIR.mkdir(parents=True, exist_ok=True)

    # 编排文件每次覆盖：它们是唯一真实来源，留在 deploy/release 里入库，
    # build/ 被 gitignore，不能作为唯一副本
    for name in [
        "docker-compose.yml",
        "env.example",
        "deploy.sh",
        "Dockerfile.backend",
        "Dockerfile.frontend",
        "nginx.conf",
        "50x.html",
    ]:
        src = DEPLOY_SRC / name
        if not src.is_file():
            err(f"缺少编排源文件 {src}")
            raise SystemExit(1)
        shutil.copy2(src, RELEASE_DIR / name)
    os.chmod(RELEASE_DIR / "deploy.sh", 0o755)
    ok("编排文件已同步（deploy.sh 权限 0755）")

    # init.sql：只用全量版。
    # remediation_init.sql 是非幂等 ALTER，放进 docker-entrypoint-initdb.d
    # 会让 MySQL 首次初始化直接失败（容器反复重启，日志只说 SQL 错误）。
    sql_src = ROOT / "xdr-server" / "sql" / "init.sql"
    if not sql_src.is_file():
        err(f"找不到 {sql_src}")
        raise SystemExit(1)
    d = RELEASE_DIR / "init-sql"
    d.mkdir(exist_ok=True)
    shutil.copy2(sql_src, d / "init.sql")
    ok(f"init-sql/init.sql（{len(sql_src.read_text(encoding='utf-8').splitlines())} 行）")

    # 探针包
    pkgs = RELEASE_DIR / "agent-packages"
    pkgs.mkdir(exist_ok=True)
    for z in ["xdr-agent-linux.zip", "xdr-agent-win.zip", "xdr-agent-win7.zip"]:
        if not (pkgs / z).is_file():
            warn(f"agent-packages/{z} 尚未生成，先跑 python scripts/build_agents.py")
    ok("agent-packages 检查完成")

    # 文档：内网部署手册必须在包里。
    # 现场没有网络、没有代码库，手册是他们唯一的依据；漏同步的话
    # docs/ 是个空目录，而"包里有 docs 目录"反而让人以为文档丢了要去找。
    doc_dir = RELEASE_DIR / "docs"
    doc_dir.mkdir(exist_ok=True)
    manuals = ["内网部署手册.md"]
    for m in manuals:
        src = ROOT / "docs" / m
        if src.is_file():
            shutil.copy2(src, doc_dir / m)
            ok(f"docs/{m}")
        else:
            err(f"缺少文档 {src} —— 现场没有这个文件就无法部署")
            raise SystemExit(1)

    ok(f"交付目录：{RELEASE_DIR}")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--skip-images", action="store_true", help="跳过镜像构建与导出")
    args = ap.parse_args()

    if not args.skip_images:
        check_jars()
        build_backend_images()
        build_frontend_image()
        check_base_images()
        save_images()
    assemble_release()

    step("完成")
    total = sum(f.stat().st_size for f in RELEASE_DIR.rglob("*") if f.is_file())
    print(f"  {RELEASE_DIR}  合计 {total / 1024 / 1024:.0f}MB")


if __name__ == "__main__":
    main()
