#!/usr/bin/env bash
# ==========================================================
# XDR 平台 - 物理隔离环境一键部署
# ----------------------------------------------------------
# 用法：
#   sudo ./deploy.sh               # 检查环境 → 导入镜像 → 启动
#   sudo ./deploy.sh --check       # 只做环境检查，不改动任何东西
#   sudo ./deploy.sh --images      # 只导入镜像
#   sudo ./deploy.sh --down        # 停止全部服务（保留数据）
#
# 为什么要有这个脚本而不是让运维照着文档敲：
#   物理隔离环境的失败代价高（改错了现场没人能帮），而每一步都有前提条件
#   （docker 版本、磁盘空间、镜像是否导入、.env 是否填全）。脚本在动手前
#   把这些前提一次性查完并给出明确结论，比事后翻日志便宜得多。
#
# 重要：本文件必须是 LF 换行。CRLF 会让 shebang 变成
#   #!/usr/bin/env bash\r
# Linux 报 "bad interpreter: No such file or directory"，且报错完全不像
# 换行符问题。仓库里的 .gitattributes 已把 *.sh 钉成 eol=lf。
# ==========================================================
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
cd "$SCRIPT_DIR"

RED=$'\033[31m'; GREEN=$'\033[32m'; YELLOW=$'\033[33m'; CYAN=$'\033[36m'; NC=$'\033[0m'
ok()   { printf '%s[+]%s %s\n' "$GREEN" "$NC" "$1"; }
warn() { printf '%s[!]%s %s\n' "$YELLOW" "$NC" "$1"; }
err()  { printf '%s[x]%s %s\n' "$RED" "$NC" "$1" >&2; }
step() { printf '\n%s==> %s%s\n' "$CYAN" "$1" "$NC"; }

MODE="${1:-}"

# 先加载 .env，后面检查端口、参数都要用到里面的值。
# set -a 让读进来的变量自动 export，compose 也会读同一份文件。
if [ -f .env ]; then
    set -a
    # shellcheck disable=SC1091
    . ./.env
    set +a
fi

# compose 命令探一次，全局复用。
# 老环境可能只有独立二进制 docker-compose，两处混用会出现
# "check 通过但 up 失败"的矛盾现象。
detect_compose() {
    if docker compose version >/dev/null 2>&1; then
        COMPOSE="docker compose"
    elif command -v docker-compose >/dev/null 2>&1; then
        COMPOSE="docker-compose"
    else
        COMPOSE=""
    fi
}
COMPOSE=""
detect_compose

# ---------------- 环境检查 ----------------
check_env() {
    step "环境检查"
    # 用累加而不是直接 return，目的是把所有问题一次性列完。
    # 只报第一个错的话，现场改一版跑一次，来回好几轮。
    local fatal=0

    if ! command -v docker >/dev/null 2>&1; then
        err "未找到 docker 命令。请先安装 Docker Engine（建议 20.10 以上）。"
        return 1
    fi
    ok "docker: $(docker --version | head -1)"

    if [ -n "$COMPOSE" ]; then
        ok "compose: $COMPOSE"
    else
        err "未找到 docker compose。Docker 20.10+ 自带（docker compose），或单独安装 docker-compose。"
        return 1
    fi

    if ! docker info >/dev/null 2>&1; then
        err "docker 守护进程未运行，或当前用户无权限访问 docker.sock。"
        err "  解决：systemctl start docker；或用 root / 加入 docker 组后重新登录。"
        return 1
    fi
    ok "docker 守护进程正常"

    # 磁盘空间：镜像解压后约 1.6GB（tar 692MB），加上 MySQL 数据。
    # MySQL 占用随采集量增长较快，实测长期运行可达数 GB，所以不按镜像大小算。
    local avail_gb=0
    avail_gb=$(df -Pk . 2>/dev/null | tail -1 | awk '{printf "%d", $4/1024/1024}' || echo 0)
    if [ "${avail_gb:-0}" -lt 20 ]; then
        warn "当前分区可用空间约 ${avail_gb}GB，建议 ≥20GB（镜像 + MySQL 数据 + 升级包）"
    else
        ok "磁盘可用空间约 ${avail_gb}GB"
    fi

    # 端口占用：内网服务器常已有 web 服务占着 80。
    local p
    for p in "${XDR_WEB_PORT:-80}" "${XDR_GATEWAY_PORT:-8000}"; do
        if command -v ss >/dev/null 2>&1; then
            if ss -ltn 2>/dev/null | grep -q ":$p "; then
                warn "端口 $p 已被占用。前端若用 80，请在 .env 里改 XDR_WEB_PORT"
            fi
        elif command -v netstat >/dev/null 2>&1; then
            if netstat -ltn 2>/dev/null | grep -q ":$p "; then
                warn "端口 $p 已被占用。前端若用 80，请在 .env 里改 XDR_WEB_PORT"
            fi
        fi
    done

    # .env 是否备齐：JWT_SECRET 缺失时 compose 会直接拒绝启动（故意的）
    if [ ! -f .env ]; then
        err "缺少 .env。执行：cp env.example .env 然后按说明填写。"
        fatal=1
    else
        local jwt enroll pw
        jwt=$(grep -E '^JWT_SECRET=' .env | cut -d= -f2- || true)
        enroll=$(grep -E '^XDR_ENROLL_SECRET=' .env | cut -d= -f2- || true)
        pw=$(grep -E '^MYSQL_ROOT_PASSWORD=' .env | cut -d= -f2- || true)

        if [ -z "$jwt" ]; then
            err ".env 中 JWT_SECRET 为空。可用 openssl rand -base64 48 生成后填入。"
            fatal=1
        elif [ "${#jwt}" -lt 32 ]; then
            warn "JWT_SECRET 只有 ${#jwt} 位，建议 ≥48 位随机串"
        else
            ok "JWT_SECRET 已设置（${#jwt} 位）"
        fi

        if [ -z "$enroll" ]; then
            err ".env 中 XDR_ENROLL_SECRET 为空，所有终端注册都会被拒。"
            fatal=1
        else
            ok "XDR_ENROLL_SECRET 已设置（${#enroll} 位）"
            # 这一项必须查：探针包出厂时已把 enroll_secret 写死在 config.yaml 里，
            # 与 .env 不一致时，终端能装上、能连上，但注册全被拒，
            # 表现是"平台看不到这台机器"，现场极难联想到密钥。
            local z found=0 skip=0
            for z in agent-packages/*.zip; do
                [ -f "$z" ] || continue
                if command -v unzip >/dev/null 2>&1; then
                    local s
                    s=$(unzip -p "$z" config.yaml 2>/dev/null | grep -E "enroll_secret" | head -1 | sed -E "s/.*enroll_secret:[[:space:]]*'?([^'\"[:space:]]*)'?.*/\1/")
                    if [ -n "$s" ]; then
                        found=1
                        if [ "$s" != "$enroll" ]; then
                            err "$(basename "$z") 内 enroll_secret 与 .env 不一致 —— 该平台终端会全部注册失败"
                            fatal=1
                        fi
                    fi
                else
                    skip=1
                fi
            done
            if [ "$found" -eq 1 ]; then
                ok "探针包内 enroll_secret 与 .env 一致"
            elif [ "$skip" -eq 1 ]; then
                warn "系统无 unzip，跳过探针包密钥一致性校验（建议手工核对）"
            fi
        fi

        if [ -z "$pw" ] || [ "$pw" = "请替换为至少28位随机串" ]; then
            err ".env 中 MYSQL_ROOT_PASSWORD 仍是占位值，必须改掉。"
            fatal=1
        fi
    fi

    # 探针包：升级服务的下载页依赖这三个文件，缺一个就是"探针文件不存在"
    local f
    for f in xdr-agent-linux.zip xdr-agent-win.zip xdr-agent-win7.zip; do
        if [ -f "agent-packages/$f" ]; then
            ok "探针包 $f（$(du -h "agent-packages/$f" | cut -f1)）"
        else
            err "缺少 agent-packages/$f —— 终端下载页对应按钮会报「探针文件不存在」"
            fatal=1
        fi
    done

    if [ -f init-sql/init.sql ]; then
        ok "init-sql/init.sql 存在（$(wc -l < init-sql/init.sql) 行）"
    else
        err "缺少 init-sql/init.sql，MySQL 首次初始化会建不出表"
        fatal=1
    fi

    if [ "$fatal" -ne 0 ]; then
        echo
        err "环境检查未通过，共 $fatal 项问题，请按上面提示逐项修正。"
        err "（未做任何改动。修好后重跑：sudo ./deploy.sh --check）"
        return 1
    fi
    return 0
}

# ---------------- 导入镜像 ----------------
load_images() {
    step "导入镜像"

    # 逐个查，把缺的一次列全。只 break 在第一个缺失上的话，
    # 现场会出现"导完这个又说缺那个"的反复。
    local img missing=0
    for img in \
        xdr/api-gateway:2.20.0 xdr/auth-service:2.20.0 xdr/asset-service:2.20.0 \
        xdr/baseline-service:2.20.0 xdr/threat-service:2.20.0 xdr/policy-service:2.20.0 \
        xdr/upgrade-service:2.20.0 xdr/compliance-service:2.20.0 xdr/insight-service:2.20.0 \
        xdr/frontend:2.20.0 mysql:8.0 redis:7.0-alpine nginx:1.27-alpine
    do
        if ! docker image inspect "$img" >/dev/null 2>&1; then
            missing=$((missing + 1))
        fi
    done

    if [ "$missing" -eq 0 ]; then
        ok "全部 13 个镜像已就绪，跳过导入"
        return 0
    fi

    warn "缺少 $missing 个镜像，开始从本地 tar 导入"

    local tar
    for tar in images/base-images-2.20.0.tar images/xdr-images-2.20.0.tar; do
        if [ ! -f "$tar" ]; then
            err "缺少 $tar —— 物理隔离环境无法从网络拉取，必须随包带入"
            return 1
        fi
        printf '    导入 %s（%s）...' "$tar" "$(du -h "$tar" | cut -f1)"
        if docker load -i "$tar" >/dev/null 2>&1; then
            printf '%s完成%s\n' "$GREEN" "$NC"
        else
            printf '%s失败%s\n' "$RED" "$NC"
            err "导入失败：$tar。若提示 no space left on device，先清理磁盘。"
            return 1
        fi
    done

    # 导入后再核一遍，防止 tar 内容与 compose 期望的 tag 不一致。
    # 镜像名差一个字符（如 redis:7-alpine vs redis:7.0-alpine）时，
    # docker load 不报错，但 up 时报 "image not found"，极难联想到。
    local still=0
    for img in \
        xdr/api-gateway:2.20.0 xdr/auth-service:2.20.0 xdr/asset-service:2.20.0 \
        xdr/baseline-service:2.20.0 xdr/threat-service:2.20.0 xdr/policy-service:2.20.0 \
        xdr/upgrade-service:2.20.0 xdr/compliance-service:2.20.0 xdr/insight-service:2.20.0 \
        xdr/frontend:2.20.0 mysql:8.0 redis:7.0-alpine nginx:1.27-alpine
    do
        if ! docker image inspect "$img" >/dev/null 2>&1; then
            err "导入后仍缺少 $img —— tar 与 compose 的 tag 不一致"
            still=1
        fi
    done
    if [ "$still" -ne 0 ]; then
        return 1
    fi
    ok "镜像导入完成（13 个）"
}

# ---------------- 启动 ----------------
start_all() {
    step "启动服务"

    # ---- 容器名冲突预检 ----
    # compose 里每个服务都写死了 container_name（xdr-mysql、api-gateway…），
    # 这是为了让运维能用短名字看日志，但代价是**跨目录冲突**：
    # 在 /root/xdr-v1 装过、又解压到 /root/xdr-v2 再装时，
    # `compose up` 直接报 "container name is already in use"，
    # 而 `compose down` 在 v2 目录里删不掉 v1 的容器（不同 project），
    # 现场会陷入"down 说停了、up 说冲突"的死循环。
    # 判断依据必须是「容器是否存在」而不是「是否有 compose 标签」。
    # 反例就在眼前：用 docker run 手工起的同名容器、或从旧卷恢复出来的容器
    # 都没有 com.docker.compose.project 标签，但它照样让 compose up 报
    # "container name is already in use"。按标签判断会漏掉这类，然后
    # 预检说"没问题"、up 却失败 —— 比没有预检更误导。
    local conflicts="" here
    here=$(pwd)
    local names="xdr-mysql xdr-redis xdr-frontend api-gateway auth-service asset-service baseline-service threat-service policy-service upgrade-service compliance-service insight-service"
    local n proj
    for n in $names; do
        if ! docker inspect "$n" >/dev/null 2>&1; then
            continue   # 不存在，不冲突
        fi
        proj=$(docker inspect "$n" \
            --format '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' \
            2>/dev/null || true)
        if [ -z "$proj" ]; then
            # 无 compose 标签：手工 docker run 起的，或从旧数据卷恢复的
            proj="（非 compose 创建，或标签已丢失）"
        fi
        if [ "$proj" != "$here" ]; then
            conflicts="$conflicts\n      $n  ← $proj"
        fi
    done

    if [ -n "$conflicts" ]; then
        err "发现同名容器已被占用（本次未启动，未做任何改动）："
        printf "$conflicts\n"
        err ""
        err "  本目录：$here"
        err ""
        err "  这在两种情况必然发生：换目录重装、或服务器上已有手工起的同名容器。"
        err "  处置，任选其一："
        err "    1) 旧部署还在这台机器上：cd <旧目录> && sudo docker compose down"
        err "    2) 确认旧容器没用了：sudo docker rm -f <上面列出的名字>"
        err "       注意：数据在数据卷/./data 里，删容器不会删数据"
        err "    3) 强行清理并重建：sudo ./deploy.sh --down 后再跑本脚本"
        return 1
    fi

    # MySQL 数据目录：首次启动用 init-sql 建库建表。若目录已存在且非空，
    # MySQL 会跳过初始化脚本 —— 这是"改了 init.sql 但表没建出来"的根因。
    if [ -d data/mysql ] && [ -n "$(ls -A data/mysql 2>/dev/null)" ]; then
        warn "data/mysql 已存在数据，MySQL 将跳过 init-sql（不会重建表结构）"
    fi

    # up 失败必须立刻停，不能继续往下走。
    # 否则会打印"部署完成"然后报"网关未响应"，把一次明确的启动失败
    # 变成一句似是而非的警告 —— 现场会去查网络，而真实原因是起不来。
    if ! $COMPOSE up -d; then
        err ""
        err "服务启动失败（见上方 compose 输出）。常见原因："
        err "  1. 容器名冲突 —— 见本节开头的预检提示"
        err "  2. 端口已被占用 —— 检查 .env 的 XDR_WEB_PORT / XDR_GATEWAY_PORT"
        err "  3. 磁盘满 —— df -h 确认 /var/lib/docker 所在分区"
        err ""
        err "已启动的容器保留在原状态，排查后可直接重跑本脚本（幂等）。"
        err "彻底清理：sudo ./deploy.sh --down 然后 sudo ./deploy.sh"
        return 1
    fi

    step "等待服务就绪（最多 180 秒）"
    # 优先用 curl；内网最小化安装常见没有 curl，退到 wget，再退到 docker 内的容器。
    # 三个都不可用时不能判失败 —— 否则明明起来了却报"未响应"。
    local i ready=0 probe=""
    if command -v curl >/dev/null 2>&1; then
        probe="curl"
    elif command -v wget >/dev/null 2>&1; then
        probe="wget"
    fi

    if [ -z "$probe" ]; then
        warn "未找到 curl/wget，跳过 HTTP 探活，请直接看下面的 docker compose ps"
    else
        for i in $(seq 1 60); do
            local code
            if [ "$probe" = "curl" ]; then
                code=$(curl -s -o /dev/null -m 3 -w '%{http_code}' \
                    -X POST http://127.0.0.1:${XDR_GATEWAY_PORT:-8000}/api/v1/auth/login 2>/dev/null || echo 000)
            else
                code=$(wget -q -S -O /dev/null -T 3 \
                    --post-data='{}' http://127.0.0.1:${XDR_GATEWAY_PORT:-8000}/api/v1/auth/login 2>&1 \
                    | grep -oE 'HTTP/[0-9.]+ [0-9]{3}' | tail -1 | awk '{print $2}' || echo 000)
            fi
            # 401/400/405 都算"网关活着"：登录接口会拒绝空请求体，
            # 这恰恰证明它处理了请求。只有 000 / 502 / 503 才算没起来。
            if echo "$code" | grep -qE '^(401|400|405)$'; then
                ready=1
                break
            fi
            sleep 3
        done

        if [ "$ready" -eq 1 ]; then
            ok "网关已响应（${XDR_GATEWAY_PORT:-8000} 端口正常）"
        else
            warn "网关在 180 秒内未响应。排查：$COMPOSE logs --tail=80 api-gateway"
        fi
    fi

    step "服务状态"
    $COMPOSE ps

    echo
    printf '%s部署完成%s\n' "$GREEN" "$NC"
    echo "  访问地址：http://<本机IP>:${XDR_WEB_PORT:-80}"
    echo
    printf '  %s登录账号：admin / admin123 —— 首次登录后请立即修改密码%s\n' "$YELLOW" "$NC"
    echo "    （这是出厂默认口令，本仓库为公开仓库，等同公开；不修改等于没有认证）"
    echo
    echo "  ---- 探针包地址必须改，否则终端注册不上 ----"
    echo "  下载页下发的 zip 内 config.yaml 里 server_url 是占位值："
    printf '    %shttp://change-me.invalid:%s%s\n' "$YELLOW" "${XDR_GATEWAY_PORT:-8000}" "$NC"
    echo "  终端装上去只会连这个不存在的域名，日志里只有“连接失败”。"
    echo "  正确的地址是：http://<本机IP>:${XDR_GATEWAY_PORT:-8000}"
    echo "  （<本机IP> 指终端能访问到的那个网卡地址，不是 127.0.0.1）"
    echo
    echo "  三种终端各自的改法（不一样，别混用）："
    echo "    Linux/麒麟：sudo ./install.sh http://<本机IP>:${XDR_GATEWAY_PORT:-8000}"
    echo "    Win10/11  ：改 config.yaml 的 agent.server_url 后再装服务"
    echo "    Win7      ：同上，但另存为必须选 UTF-8（记事本默认 ANSI 会启动失败）"
    echo "  详见 docs/内网部署手册.md 第 5 节。"
    echo
    echo "  后续排查："
    echo "    $COMPOSE ps                          # 9 个后端应全部 Up (healthy)"
    echo "    $COMPOSE logs -f api-gateway         # 看网关日志"
    echo "    $COMPOSE restart auth-service        # 单服务重启"
}

case "$MODE" in
    --check)
        if check_env; then
            printf '\n%s全部检查通过，可以执行 sudo ./deploy.sh%s\n' "$GREEN" "$NC"
        else
            exit 1
        fi
        ;;
    --images)
        load_images
        ;;
    --down)
        step "停止服务"
        $COMPOSE down
        ok "已停止（数据保留在 ./data）"
        ;;
    "")
        check_env
        load_images
        start_all
        ;;
    *)
        err "未知参数：$MODE"
        echo "用法：$0 [--check|--images|--down]"
        exit 2
        ;;
esac
