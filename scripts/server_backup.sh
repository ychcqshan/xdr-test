#!/usr/bin/env bash
# XDR 服务端升级前备份（在服务器上以 root 执行）
#   1) 记录容器/镜像现状，便于回撤时按原镜像重建
#   2) 打包后端 compose、jar、前端静态资源、探针分发包、nginx 配置
#   3) 逻辑备份全部 xdr_* 数据库（单事务，不锁表）
# 产物：/root/xdr/backups/<时间戳>/  附 MANIFEST.txt 与校验和
set -euo pipefail

TS="$(date +%Y%m%d-%H%M%S)"
BK="/root/xdr/backups/${TS}"
mkdir -p "$BK"

echo "==> 备份目录: $BK"

echo "==> 1/6 记录运行态"
docker ps -a --format '{{.Names}}\t{{.Image}}\t{{.Status}}' > "$BK/docker-ps.txt" || true
docker images --format '{{.Repository}}:{{.Tag}}\t{{.ImageID}}' > "$BK/docker-images.txt" || true
uname -a > "$BK/system.txt"
nginx -v >> "$BK/system.txt" 2>&1 || true
( cd /root/xdr/backend 2>/dev/null && docker-compose config > "$BK/docker-compose.resolved.yml" 2>/dev/null ) || true

echo "==> 2/6 后端程序与配置"
if [ -d /root/xdr/backend ]; then
  # data/ 是 MySQL 数据目录（约 1.2G），逻辑备份已覆盖，不重复打包，也避免拷贝运行中的表空间
  tar -czf "$BK/backend.tar.gz" -C /root/xdr \
      --exclude='backend/logs' --exclude='backend/data' --exclude='*.log' backend
fi

echo "==> 3/6 前端静态资源"
if [ -d /var/www/html ]; then
  tar -czf "$BK/html.tar.gz" -C /var/www html
fi

echo "==> 4/6 探针分发包"
if [ -d /root/xdr/agent ]; then
  tar -czf "$BK/agent.tar.gz" -C /root/xdr agent
fi

echo "==> 5/6 nginx 配置"
tar -czf "$BK/nginx-conf.tar.gz" -C /etc nginx 2>/dev/null \
  || echo "    （未找到 /etc/nginx，跳过）"

echo "==> 6/6 数据库逻辑备份"
MYSQL_C="$(docker ps --format '{{.Names}}' | grep -iE 'mysql' | head -1 || true)"
if [ -n "${MYSQL_C}" ]; then
  DBS="$(docker exec "$MYSQL_C" sh -c 'mysql -uroot -p"$MYSQL_ROOT_PASSWORD" -N -e "show databases"' 2>/dev/null \
        | grep -E '^xdr_' | tr '\n' ' ' || true)"
  if [ -n "${DBS}" ]; then
    echo "    容器 ${MYSQL_C}，库: ${DBS}"
    docker exec "$MYSQL_C" sh -c \
      "exec mysqldump -uroot -p\"\$MYSQL_ROOT_PASSWORD\" --single-transaction --routines --events --databases ${DBS}" \
      | gzip > "$BK/mysql-xdr.sql.gz"
  else
    echo "    [!] 未发现 xdr_* 数据库，跳过"
  fi
else
  echo "    [!] 未发现 mysql 容器，若是宿主机 MySQL 请手动备份"
fi

{
  echo "备份时间: ${TS}"
  echo "主机: $(hostname)"
  echo
  echo "内容:"
  for f in "$BK"/*; do
    printf '  %-28s %10s\n' "$(basename "$f")" "$(du -h "$f" | cut -f1)"
  done
  echo
  echo "回撤: bash /root/xdr/scripts/server_restore.sh ${BK}"
} > "$BK/MANIFEST.txt"

( cd "$BK" && sha256sum ./* > SHA256SUMS 2>/dev/null ) || true

echo
cat "$BK/MANIFEST.txt"
echo "==> 完成：$(du -sh "$BK" | cut -f1)"
