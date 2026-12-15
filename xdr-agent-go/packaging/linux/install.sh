#!/usr/bin/env bash
# XDR Linux / 银河麒麟终端探针（Go 版）安装脚本
# 用法：
#   sudo ./install.sh <server_url> [binary]
#   sudo ./install.sh                  # 已有 config.yaml 时只做升级/重装
# 示例：
#   sudo ./install.sh http://111.229.201.185
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
INSTALL_DIR="${XDR_INSTALL_DIR:-/opt/xdr-agent}"
SERVICE_NAME="xdr-agent"

if [ "$(id -u)" != "0" ]; then
  echo "[-] 请使用 root 运行（sudo ./install.sh）" >&2
  exit 1
fi

# 架构映射为 Go 交叉编译产物后缀
ARCH_RAW="$(uname -m)"
case "$ARCH_RAW" in
  x86_64|amd64) GOARCH="amd64" ;;
  aarch64|arm64) GOARCH="arm64" ;;
  loongarch64|loong64) GOARCH="loong64" ;;
  *) echo "[-] 不支持的 CPU 架构: $ARCH_RAW（支持 x86_64/aarch64/loongarch64）" >&2; exit 1 ;;
esac

BIN_SRC="${2:-}"
if [ -z "$BIN_SRC" ]; then
  for cand in "$SCRIPT_DIR/xdr-agent-linux-$GOARCH" "$SCRIPT_DIR/xdr-agent"; do
    if [ -f "$cand" ]; then
      BIN_SRC="$cand"
      break
    fi
  done
fi
if [ -z "$BIN_SRC" ] || [ ! -f "$BIN_SRC" ]; then
  echo "[-] 未找到适用于 $GOARCH 的二进制（期望 xdr-agent-linux-$GOARCH）" >&2
  exit 1
fi
if [ "$(head -c 4 "$BIN_SRC" | od -An -tx1 | tr -d ' \n')" != "7f454c46" ]; then
  echo "[-] $BIN_SRC 不是 Linux ELF 可执行文件" >&2
  exit 1
fi

SERVER_URL="${1:-}"
mkdir -p "$INSTALL_DIR/logs" "$INSTALL_DIR/cache"

# systemd 运行中先停服：否则覆盖正在运行的二进制会触发 "Text file busy"
if command -v systemctl >/dev/null 2>&1 && systemctl is-active --quiet "$SERVICE_NAME" 2>/dev/null; then
  systemctl stop "$SERVICE_NAME"
  sleep 1
fi

echo "[*] 安装二进制到 $INSTALL_DIR/xdr-agent ($GOARCH)"
install -m 0755 "$BIN_SRC" "$INSTALL_DIR/xdr-agent.new"
# 原子替换，保留旧 inode 不被运行中进程占用
mv -f "$INSTALL_DIR/xdr-agent.new" "$INSTALL_DIR/xdr-agent"

if [ -f "$INSTALL_DIR/config.yaml" ]; then
  if [ -n "$SERVER_URL" ]; then
    # 仅更新 server_url 行，保留 agent_id、user_info 等现场配置
    sed -i "s|^\([[:space:]]*server_url:[[:space:]]*\).*|\1$SERVER_URL|" "$INSTALL_DIR/config.yaml"
    echo "[*] 已更新 server_url = $SERVER_URL"
  else
    echo "[*] 保留已有配置 $INSTALL_DIR/config.yaml"
  fi
else
  if [ -n "$SERVER_URL" ]; then
    sed "s|^\([[:space:]]*server_url:[[:space:]]*\).*|\1$SERVER_URL|" "$SCRIPT_DIR/config.yaml" > "$INSTALL_DIR/config.yaml"
  else
    cp "$SCRIPT_DIR/config.yaml" "$INSTALL_DIR/config.yaml"
  fi
  chmod 0600 "$INSTALL_DIR/config.yaml"
  echo "[*] 已生成配置 $INSTALL_DIR/config.yaml"
fi

# 若从旧版拷贝过令牌，保留在安装目录根下（不覆盖）
if [ -f "$SCRIPT_DIR/.agent_token" ] && [ ! -f "$INSTALL_DIR/.agent_token" ]; then
  cp "$SCRIPT_DIR/.agent_token" "$INSTALL_DIR/.agent_token"
  chmod 0600 "$INSTALL_DIR/.agent_token"
fi

UNIT_SRC="$SCRIPT_DIR/xdr-agent.service"
if [ -f "$UNIT_SRC" ] && command -v systemctl >/dev/null 2>&1; then
  install -m 0644 "$UNIT_SRC" "/etc/systemd/system/$SERVICE_NAME.service"
  systemctl daemon-reload
  systemctl enable "$SERVICE_NAME" >/dev/null 2>&1 || true
  systemctl restart "$SERVICE_NAME"
  sleep 2
  if systemctl is-active --quiet "$SERVICE_NAME"; then
    echo "[+] 服务已启动: systemctl status $SERVICE_NAME"
  else
    echo "[!] 服务未处于 active，请查看: journalctl -u $SERVICE_NAME -n 50 --no-pager"
  fi
else
  echo "[!] 未检测到 systemd，可手动运行: $INSTALL_DIR/xdr-agent"
fi

echo "[*] 自检: $INSTALL_DIR/xdr-agent --doctor"
"$INSTALL_DIR/xdr-agent" --doctor || true
