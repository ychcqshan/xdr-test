#!/usr/bin/env bash
# XDR 服务端回撤（在服务器上以 root 执行）
#   默认只回撤程序与静态资源（数据库不动）；
#   加 --with-db 连数据库一起恢复到备份时刻。
# 用法：
#   bash server_restore.sh /root/xdr/backups/20261212-230000
#   bash server_restore.sh /root/xdr/backups/20261212-230000 --with-db
set -euo pipefail

BK="${1:-}"
WITH_DB="${2:-}"
if [ -z "$BK" ] || [ ! -d "$BK" ]; then
  echo "用法: $0 <备份目录> [--with-db]"
  echo "可用备份:"
  ls -1 /root/xdr/backups 2>/dev/null | tail -10
  exit 1
fi

echo "==> 回撤来源: $BK"
if [ -f "$BK/SHA256SUMS" ]; then
  ( cd "$BK" && sha256sum -c SHA256SUMS --quiet ) || { echo "[!] 备份文件校验失败，已中止"; exit 1; }
  echo "    校验和通过"
fi

# 保留一份回撤前的现状，回撤本身也可能是误操作
SAFE="/root/xdr/backups/pre-restore-$(date +%Y%m%d-%H%M%S)"
mkdir -p "$SAFE"
[ -d /var/www/html ] && tar -czf "$SAFE/html.tar.gz" -C /var/www html || true
echo "==> 已保存回撤前静态资源: $SAFE"

echo "==> 停止应用容器（保留 mysql/redis）"
for c in $(docker ps --format '{{.Names}}' | grep -vE 'mysql|redis' || true); do
  docker rm -f "$c" >/dev/null 2>&1 || true
  echo "    已删除容器 $c"
done

if [ -f "$BK/html.tar.gz" ]; then
  echo "==> 恢复前端静态资源"
  rm -rf /var/www/html
  tar -xzf "$BK/html.tar.gz" -C /var/www
  chown -R www-data:www-data /var/www/html 2>/dev/null || true
fi

if [ -f "$BK/backend.tar.gz" ]; then
  echo "==> 恢复后端程序"
  rm -rf /root/xdr/backend
  tar -xzf "$BK/backend.tar.gz" -C /root/xdr
fi

if [ -f "$BK/agent.tar.gz" ]; then
  echo "==> 恢复探针分发包"
  rm -rf /root/xdr/agent
  tar -xzf "$BK/agent.tar.gz" -C /root/xdr
fi

if [ "$WITH_DB" = "--with-db" ]; then
  MYSQL_C="$(docker ps --format '{{.Names}}' | grep -iE 'mysql' | head -1 || true)"
  if [ -n "$MYSQL_C" ] && [ -f "$BK/mysql-xdr.sql.gz" ]; then
    echo "==> 恢复数据库（$MYSQL_C）"
    gunzip -c "$BK/mysql-xdr.sql.gz" | docker exec -i "$MYSQL_C" \
      sh -c 'exec mysql -uroot -p"$MYSQL_ROOT_PASSWORD"'
  else
    echo "[!] 缺少数据库备份或 mysql 容器，跳过数据库恢复"
  fi
fi

echo "==> 重新拉起 compose"
cd /root/xdr/backend
docker-compose up -d --no-recreate 2>/dev/null || docker compose up -d
sleep 8
docker ps --format '{{.Names}}\t{{.Status}}'
echo "==> 回撤完成，请验证 http://$(hostname -I | awk '{print $1}')/"
