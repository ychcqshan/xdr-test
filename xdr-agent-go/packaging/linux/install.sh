#!/usr/bin/env bash
# XDR Linux / 银河麒麟终端探针（Go 版）安装脚本
#
# 用法：
#   sudo ./install.sh <server_url> [binary] [options]
#   sudo ./install.sh                  # 已有 config.yaml 时只做升级/重装
#
# 终端登记（归属单位/使用人）支持三种入口，按优先级从高到低：
#   1) 命令行静默传入（适合批量部署、Ansible、PXE 后置脚本）
#        sudo ./install.sh http://1.2.3.4 --unit1=某局 --unit2=某处 --user=张三
#   2) 安装期交互填写（有终端 TTY 且未传参数时逐个询问，回车跳过）
#   3) 服务端事后覆盖（资产详情页的"终端登记"表单，随时可改）
#
# 为什么要在安装时采集：Linux 服务器多由运维批量装机，装完就进机房，
# 事后让每台机器的人去网页上填单位是不现实的；而单位归属直接决定数据权限
# （非管理员按单位过滤），缺失会让终端在非管理员的列表里"看不见"。
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "$0")" && pwd)"
INSTALL_DIR="${XDR_INSTALL_DIR:-/opt/xdr-agent}"
SERVICE_NAME="xdr-agent"

# ---------- 参数解析 ----------
# 位置参数：$1=server_url，$2=binary；其余用 --key=value
POSITIONAL=()
declare -A OPT=()
for arg in "$@"; do
  case "$arg" in
    --unit1=*|--unit2=*|--unit3=*|--unit4=*|--dept=*|--user=*|--post=*|--phone=*|--email=*|--secret=*)
      OPT["${arg%%=*}"]="${arg#*=}"
      ;;
    --non-interactive|-y)
      OPT["--non-interactive"]="1"
      ;;
    --help|-h)
      sed -n '2,22p' "$0" | sed 's/^# \{0,1\}//'
      exit 0
      ;;
    -*)
      echo "[-] 未知参数: $arg（用 --help 查看支持项）" >&2
      exit 2
      ;;
    *)
      POSITIONAL+=("$arg")
      ;;
  esac
done
SERVER_URL="${POSITIONAL[0]:-}"
BIN_SRC="${POSITIONAL[1]:-}"

if [ "$(id -u)" != "0" ]; then
  echo "[-] 请使用 root 运行（sudo ./install.sh）" >&2
  exit 1
fi

# ---------- 架构探测 ----------
ARCH_RAW="$(uname -m)"
case "$ARCH_RAW" in
  x86_64|amd64) GOARCH="amd64" ;;
  aarch64|arm64) GOARCH="arm64" ;;
  loongarch64|loong64) GOARCH="loong64" ;;
  *) echo "[-] 不支持的 CPU 架构: $ARCH_RAW（支持 x86_64/aarch64/loongarch64）" >&2; exit 1 ;;
esac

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

# ---------- 配置文件 ----------
CONF="$INSTALL_DIR/config.yaml"
if [ ! -f "$CONF" ]; then
  cp "$SCRIPT_DIR/config.yaml" "$CONF"
  echo "[*] 已生成配置 $CONF"
else
  echo "[*] 复用已有配置 $CONF（仅更新本次显式指定的字段）"
fi

if [ -n "$SERVER_URL" ]; then
  sed -i "s|^\([[:space:]]*server_url:[[:space:]]*\).*|\1$SERVER_URL|" "$CONF"
  echo "[*] server_url = $SERVER_URL"
fi

# 注册凭证：命令行 > 环境变量 > 已有配置。批量部署时不建议写进命令行（会留在 shell history）
if [ -n "${OPT[--secret]:-}" ]; then
  if grep -qE '^[[:space:]]*enroll_secret:' "$CONF"; then
    sed -i "s|^\([[:space:]]*enroll_secret:[[:space:]]*\).*|\1${OPT[--secret]}|" "$CONF"
  else
    sed -i "/^agent:/a\\  enroll_secret: ${OPT[--secret]}" "$CONF"
  fi
  echo "[*] 已写入注册凭证"
elif [ -n "${XDR_ENROLL_SECRET:-}" ]; then
  echo "[*] 检测到环境变量 XDR_ENROLL_SECRET，将由探针运行时读取（不写入磁盘）"
fi

# ---------- 终端登记 ----------
# set_yaml_kv <section> <key> <value>
# 只改目标行，保留其它注释与字段顺序；key 不存在时插入到该 section 头部之后。
set_yaml_kv() {
  local section="$1" key="$2" value="$3"
  # 值里可能含 & | \ 等 sed 特殊字符（单位名带"&"并不罕见），先转义分隔符
  local esc
  esc="$(printf '%s' "$value" | sed -e 's/[\\|&]/\\&/g')"
  if grep -qE "^[[:space:]]*${key}:" "$CONF"; then
    # 只在 user_info 段内替换：先定位段落再替换，避免误改同名 key
    awk -v sec="$section" -v k="$key" -v v="$value" '
      /^[^[:space:]#]/ { insec = ($0 ~ "^"sec":") }
      insec && $0 ~ "^[[:space:]]*"k":" { print "  " k ": " v; next }
      { print }
    ' "$CONF" > "$CONF.tmp" && mv -f "$CONF.tmp" "$CONF"
  else
    awk -v sec="$section" -v k="$key" -v v="$value" '
      { print }
      $0 ~ "^"sec":[[:space:]]*$" && !done { print "  " k ": " v; done=1 }
    ' "$CONF" > "$CONF.tmp" && mv -f "$CONF.tmp" "$CONF"
  fi
  chmod 0600 "$CONF"
  : "$esc"
}

ask() {
  # ask <提示> <当前值>  返回用户输入（空则保留当前值）
  local prompt="$1" current="$2" input
  if [ -n "$current" ]; then
    printf '%s [%s]: ' "$prompt" "$current" >&2
  else
    printf '%s: ' "$prompt" >&2
  fi
  if ! read -r input; then
    echo "" >&2
    printf '%s' "$current"
    return
  fi
  if [ -z "$input" ]; then
    printf '%s' "$current"
  else
    printf '%s' "$input"
  fi
}

current_val() {
  # 从 config.yaml 的 user_info 段读当前值（无则空）
  awk -v k="$1" '
    /^[^[:space:]#]/ { insec = ($0 ~ "^user_info:") }
    insec && $0 ~ "^[[:space:]]*"k":" {
      sub("^[[:space:]]*"k":[[:space:]]*", "")
      gsub(/^["'\'']|["'\'']$/, "")
      print; exit
    }
  ' "$CONF"
}

declare -A FIELD=( [unit1]="一级单位" [unit2]="二级单位" [unit3]="三级单位" [unit4]="四级单位" \
                   [dept]="部门" [user]="使用人" [post]="职务" [phone]="联系电话" [email]="邮箱" )
declare -A YAMLKEY=( [unit1]="unit_level1" [unit2]="unit_level2" [unit3]="unit_level3" [unit4]="unit_level4" \
                     [dept]="department" [user]="username" [post]="post" [phone]="phone" [email]="email" )

REPORTED=0
for f in unit1 unit2 unit3 unit4 dept user post phone email; do
  optkey="--${f}"
  val="${OPT[$optkey]:-}"
  if [ -n "$val" ]; then
    set_yaml_kv user_info "${YAMLKEY[$f]}" "$val"
    REPORTED=$((REPORTED+1))
  fi
done

if [ "$REPORTED" -gt 0 ]; then
  echo "[*] 已写入终端登记信息 $REPORTED 项"
elif [ -z "${OPT[--non-interactive]:-}" ] && [ -t 0 ] && [ -t 1 ]; then
  # 交互模式：仅在真正的 TTY 下询问，避免被 CI/重定向 stdin 时卡死
  echo ""
  echo "=== 终端登记（用于资产归属与数据权限，可全部回车跳过，事后在网页上改） ==="
  for f in unit1 unit2 unit3 unit4 dept user post phone email; do
    cur="$(current_val "${YAMLKEY[$f]}")"
    ans="$(ask "  ${FIELD[$f]}" "$cur")"
    if [ "$ans" != "$cur" ]; then
      set_yaml_kv user_info "${YAMLKEY[$f]}" "$ans"
    fi
  done
  echo "=== 登记信息已保存到 $CONF ==="
  echo ""
else
  echo "[*] 跳过终端登记（非交互安装且未传 --unit1/--user 等参数）"
  echo "    可事后在资产详情页的「终端登记」中补填，或用以下方式重装："
  echo "    sudo ./install.sh <server_url> --unit1=单位 --unit2=处室 --user=使用人 --phone=手机号"
fi

# 若从旧版拷贝过令牌，保留在安装目录根下（不覆盖）
if [ -f "$SCRIPT_DIR/.agent_token" ] && [ ! -f "$INSTALL_DIR/.agent_token" ]; then
  cp "$SCRIPT_DIR/.agent_token" "$INSTALL_DIR/.agent_token"
  chmod 0600 "$INSTALL_DIR/.agent_token"
fi

# ---------- systemd 服务 ----------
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
