#!/usr/bin/env bash
# ==========================================================
# 生成自签证书（自测 / 内网过渡用）
# ----------------------------------------------------------
# 生产环境应使用内网 CA 签发，并把 CA 证书分发给探针（agent.ca_bundle）：
# 自签证书每台服务器一张，换机器就要重发，长期维护成本反而更高。
#
# 用法:
#   bash scripts/gen_selfsigned_cert.sh                    # CN=localhost
#   bash scripts/gen_selfsigned_cert.sh xdr.example.com    # 指定域名
#   bash scripts/gen_selfsigned_cert.sh 111.229.201.185    # 用公网 IP
#
# 产出:
#   deploy/frontend/certs/server.key    私钥（600）
#   deploy/frontend/certs/server.crt    证书 + SAN
# ==========================================================
set -euo pipefail

HOST="${1:-localhost}"
OUT_DIR="$(cd "$(dirname "$0")/.." && pwd)/deploy/frontend/certs"

if ! command -v openssl >/dev/null 2>&1; then
    echo "[-] 未找到 openssl，无法生成证书" >&2
    exit 1
fi

mkdir -p "$OUT_DIR"

# SAN 必须显式写：现代浏览器与 requests 都已忽略 CN，只看 subjectAltName。
# 只写 CN 会得到"证书对此域名无效"，而错误信息不会提示是 SAN 缺失导致的。
if [[ "$HOST" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
    SAN="IP:$HOST"
else
    SAN="DNS:$HOST"
fi
# 同时带上 localhost，便于容器内自测与健康检查
SAN="$SAN,DNS:localhost,IP:127.0.0.1"

echo "[+] 生成自签证书: $HOST"
echo "    SAN = $SAN"

openssl req -x509 -newkey rsa:2048 -sha256 -days 825 -nodes \
    -keyout "$OUT_DIR/server.key" \
    -out "$OUT_DIR/server.crt" \
    -subj "/C=CN/O=XDR/OU=IT/CN=$HOST" \
    -addext "subjectAltName=$SAN" \
    -addext "basicConstraints=critical,CA:FALSE" \
    -addext "keyUsage=critical,digitalSignature,keyEncipherment" \
    -addext "extendedKeyUsage=serverAuth" 2>/dev/null

chmod 600 "$OUT_DIR/server.key"
chmod 644 "$OUT_DIR/server.crt"

echo "[+] 完成:"
echo "    证书 $OUT_DIR/server.crt"
echo "    私钥 $OUT_DIR/server.key"
echo ""
echo "下一步:"
echo "  1. 容器挂载:  - ../frontend/certs:/etc/nginx/certs:ro"
echo "                - ../frontend/nginx-tls.conf:/etc/nginx/conf.d/default.conf:ro"
echo "  2. 探针信任:  config.yaml 设 agent.server_url: https://$HOST"
echo "                agent.ca_bundle: server.crt（随安装包一起下发）"
echo ""
echo "核实指纹（分发 CA 时应让现场比对，防止发错文件）:"
openssl x509 -in "$OUT_DIR/server.crt" -noout -fingerprint -sha256 | sed 's/^/    /'
echo "有效期:"
openssl x509 -in "$OUT_DIR/server.crt" -noout -dates | sed 's/^/    /'
