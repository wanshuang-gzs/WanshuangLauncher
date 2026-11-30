#!/usr/bin/env bash
# 晚霜联机中继服务器 · Linux 一键安装
# 用法：curl -fsSL https://raw.githubusercontent.com/wanshuang-gzs/WanshuangLauncher/main/relay-server/install.sh | sudo bash
set -euo pipefail

RAW="${WSL_RELAY_RAW:-https://raw.githubusercontent.com/wanshuang-gzs/WanshuangLauncher/main/relay-server}"
DIR="${WSL_RELAY_DIR:-/opt/wanshuang-relay}"
HTTP_PORT="${WSL_RELAY_HTTP_PORT:-6666}"
TCP_PORT="${WSL_RELAY_TCP_PORT:-6667}"
SERVICE="wanshuang-relay"
SMS_URL="${WSL_SMS_URL:-http://43.108.54.93:6666}"
SMS_KEY="${WSL_SMS_API_KEY:-}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]:-$0}")" >/dev/null 2>&1 && pwd || pwd)"

if [ "$(id -u)" != "0" ]; then
  echo "请使用 root 权限运行，例如：sudo bash install.sh"
  exit 1
fi

if [ -z "$SMS_KEY" ] && [ -r /dev/tty ]; then
  printf '请输入旧版短信 API Key（账号绑定不需要，直接回车跳过）: ' > /dev/tty
  if ! IFS= read -r -s -t 60 SMS_KEY < /dev/tty; then SMS_KEY=""; fi
  printf '\n' > /dev/tty
fi

echo "==> 检查 Node.js ..."
NEED_NODE=1
if command -v node >/dev/null 2>&1; then
  MAJOR="$(node -p "process.versions.node.split('.')[0]" 2>/dev/null || echo 0)"
  if [ "$MAJOR" -ge 18 ]; then NEED_NODE=0; fi
fi

if [ "$NEED_NODE" = "1" ]; then
  echo "==> 未检测到 Node.js 18+，正在安装 Node.js 20 ..."
  if command -v apt-get >/dev/null 2>&1; then
    curl -fsSL https://deb.nodesource.com/setup_20.x | bash -
    apt-get install -y nodejs
  elif command -v dnf >/dev/null 2>&1; then
    curl -fsSL https://rpm.nodesource.com/setup_20.x | bash -
    dnf install -y nodejs
  elif command -v yum >/dev/null 2>&1; then
    curl -fsSL https://rpm.nodesource.com/setup_20.x | bash -
    yum install -y nodejs
  else
    echo "无法自动安装 Node.js，请先手动安装 Node.js 18+ 后重试。"
    exit 1
  fi
fi

NODE_BIN="$(command -v node)"
echo "==> Node.js: $($NODE_BIN -v)"

echo "==> 安装服务端程序 ..."
mkdir -p "$DIR/data"
if [ -f "$SCRIPT_DIR/server.js" ]; then
  cp "$SCRIPT_DIR/server.js" "$DIR/server.js"
else
  curl -fsSL "$RAW/server.js" -o "$DIR/server.js"
fi

ENV_DIR="/etc/wanshuang-relay"
ENV_FILE="$ENV_DIR/sms.env"
if [ -n "$SMS_KEY" ]; then
  install -d -m 700 "$ENV_DIR"
  printf 'WSL_SMS_API_KEY=%s\n' "$SMS_KEY" > "$ENV_FILE"
  chmod 600 "$ENV_FILE"
fi

echo "==> 创建 systemd 服务 ..."
{
  cat <<EOF
[Unit]
Description=Wanshuang Relay Server
After=network.target

[Service]
Type=simple
WorkingDirectory=$DIR
ExecStart=$NODE_BIN $DIR/server.js
Restart=always
RestartSec=3
Environment=WSL_RELAY_DATA=$DIR/data
Environment=WSL_RELAY_HTTP_PORT=$HTTP_PORT
Environment=WSL_RELAY_TCP_PORT=$TCP_PORT
Environment=WSL_SMS_URL=$SMS_URL
EnvironmentFile=-$ENV_FILE
EOF
  cat <<EOF

[Install]
WantedBy=multi-user.target
EOF
} > "/etc/systemd/system/${SERVICE}.service"
chmod 600 "/etc/systemd/system/${SERVICE}.service"

systemctl daemon-reload
systemctl enable "$SERVICE" >/dev/null
systemctl restart "$SERVICE"
sleep 2

echo
echo "==> 部署完成！服务状态如下："
systemctl --no-pager --full status "$SERVICE" | head -n 12 || true
echo
echo "==> 服务器信息（请保存）："
cat "$DIR/data/startup.log" 2>/dev/null | tail -n 20 || journalctl -u "$SERVICE" -n 30 --no-pager

IP="$(hostname -I 2>/dev/null | awk '{print $1}')"
echo
echo "管理后台：http://${IP:-服务器IP}:${HTTP_PORT}"
echo "短信服务：$SMS_URL"
if [ -f "$ENV_FILE" ]; then
  echo "短信 Key：已写入 $ENV_FILE（仅 root 可读）"
else
  echo "短信 Key：未配置，验证码将打印在服务日志中"
fi
echo "请确保防火墙已放行 TCP ${HTTP_PORT} 与 TCP ${TCP_PORT}。"
echo "忘记临时密码可执行：node $DIR/server.js --reset-password"
