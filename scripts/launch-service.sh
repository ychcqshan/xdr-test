#!/bin/bash
# 启动单个 XDR 后端服务（含网关）。日志落盘到 logs/<name>.log。
#
# 为什么要有这个脚本而不是每次手敲 java -jar：
#   1. 数据库/Redis 端口、密钥文件位置这些环境变量必须一致，敲漏一个就连不上；
#   2. 日志必须落盘 —— 后台任务只看最后一条输出，进程被清理后日志就丢了；
#   3. java 的定位问题（见下）。
#
# 关于 java 定位（踩过的坑）：
#   PowerShell / 计划任务 / env -i 这类"干净环境"里，PATH 可能不含 JDK，
#   直接 exec java 会以 **127 (command not found)** 退出。
#   这种失败特别容易被误读成"服务启动失败"，实际是根本没执行到 java。
#   所以这里先按 JAVA_HOME → PATH 的顺序找，找不到就明确报错并给出原因，
#   不让它退化成一个无信息的 127。
#
# 用法：
#   scripts/launch-service.sh insight-service
#   scripts/launch-service.sh api-gateway

set -u

NAME=${1:-}
if [ -z "$NAME" ]; then
    echo "用法: $0 <模块目录名>，例如 insight-service / api-gateway" >&2
    exit 2
fi

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"

# ---------- java 定位 ----------
if [ -n "${JAVA_HOME:-}" ] && [ -x "$JAVA_HOME/bin/java" ]; then
    JAVA="$JAVA_HOME/bin/java"
elif command -v java >/dev/null 2>&1; then
    JAVA="$(command -v java)"
else
    echo "[!] 找不到 java。请设置 JAVA_HOME，或把 JDK 的 bin 目录加入 PATH。" >&2
    echo "    当前 PATH=$PATH" >&2
    exit 127
fi

# ---------- 服务清单与端口 ----------
# 与 scripts/service-map.ps1 保持一致；两边漂移会导致"改了这边那边连错库"。
case "$NAME" in
    api-gateway)        PORT=8000 ;;
    auth-service)       PORT=8001 ;;
    asset-service)      PORT=8002 ;;
    baseline-service)   PORT=8003 ;;
    threat-service)     PORT=8004 ;;
    policy-service)     PORT=8005 ;;
    upgrade-service)    PORT=8006 ;;
    compliance-service) PORT=8007 ;;
    insight-service)    PORT=8008 ;;
    *)
        echo "[!] 未知服务：$NAME" >&2
        exit 2
        ;;
esac

JAR="$ROOT/xdr-server/$NAME/target/$NAME-1.0.0-SNAPSHOT.jar"
if [ ! -f "$JAR" ]; then
    echo "[!] 缺少 JAR：$JAR" >&2
    echo "    先执行：cd xdr-server && mvn -pl $NAME -am package -DskipTests" >&2
    exit 1
fi

# ---------- 环境变量 ----------
# 3307 是容器实例端口。本机 3306 常被别的 MySQL 占用且口令不同，
# 连错的表现是 Access denied，很像"代码问题"，实际只是端口选错。
export XDR_DB_HOST=${XDR_DB_HOST:-localhost}
export XDR_DB_PORT=${XDR_DB_PORT:-3307}
export SPRING_DATA_REDIS_HOST=${SPRING_DATA_REDIS_HOST:-localhost}
export SPRING_DATA_REDIS_PORT=${SPRING_DATA_REDIS_PORT:-6379}
unset http_proxy https_proxy HTTP_PROXY HTTPS_PROXY

# 探针注册密钥：仅 auth-service 用，其余服务读到也无影响
if [ -r "$ROOT/artifacts/creds/enroll_secret.txt" ]; then
    XDR_ENROLL_SECRET="$(cat "$ROOT/artifacts/creds/enroll_secret.txt")"
    export XDR_ENROLL_SECRET
fi

# ---------- 启动 ----------
mkdir -p "$ROOT/logs"
LOG="$ROOT/logs/$NAME.log"
: > "$LOG"
echo "[$(date '+%F %T')] 启动 $NAME (port $PORT, java $JAVA)" >> "$LOG"

cd "$ROOT/xdr-server/$NAME" || exit 1
exec "$JAVA" -jar "target/$NAME-1.0.0-SNAPSHOT.jar" >> "$LOG" 2>&1
