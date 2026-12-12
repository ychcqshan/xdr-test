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
  # SHA256SUMS 自身不参与校验（生成顺序不同会自指）
  if grep -v 'SHA256SUMS' "$BK/SHA256SUMS" > "$BK/.sums.tmp"; then
    ( cd "$BK" && sha256sum -c .sums.tmp --quiet ) || { echo "[!] 备份文件校验失败，已中止"; rm -f "$BK/.sums.tmp"; exit 1; }
    rm -f "$BK/.sums.tmp"
  fi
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
  # 注意：备份刻意排除了 backend/data（MySQL 数据目录），所以这里绝不能 rm -rf backend，
  # 只能覆盖式解包，否则会把正在使用的库文件删掉。
  echo "==> 恢复后端程序（覆盖式解包，保留 data/ 数据目录）"
  tar -xzf "$BK/backend.tar.gz" -C /root/xdr --overwrite
  # 备份里没有 insight-service（旧版本没有该服务），解包后清掉新版残留，避免 compose 拉起不存在的服务
  if ! grep -q 'insight-service' /root/xdr/backend/docker-compose.yml 2>/dev/null; then
    rm -f /root/xdr/backend/insight-service-1.0.0-SNAPSHOT.jar
    echo "    已移除新版 insight-service jar（旧 compose 不含该服务）"
  fi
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
