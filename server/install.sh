#!/usr/bin/env bash
# Installs or upgrades the Skyphone backend as a systemd service (Ubuntu 22.04+, Debian 12+).
#   sudo bash install.sh PUBLIC_IP [PORT]
set -euo pipefail

HOST=${1:-}; PORT=${2:-8443}
APP=/opt/skyphone; DATA=/var/lib/skyphone; ENV=/etc/skyphone.env
SRC=$(cd "$(dirname "$0")" && pwd)

[ "$(id -u)" = 0 ] || { echo "请用 sudo 执行"; exit 1; }
[[ $HOST =~ ^[A-Za-z0-9.:-]+$ && $PORT =~ ^[0-9]+$ ]] || { echo "用法：sudo bash install.sh 公网IP [端口]"; exit 1; }

echo "== 安装依赖"
export DEBIAN_FRONTEND=noninteractive
apt-get update -qq
apt-get install -y -qq python3 python3-venv openssl >/dev/null
/usr/bin/python3 -c 'import sys; sys.exit(sys.version_info < (3, 10))' || {
  echo "系统自带的 Python 低于 3.10，请使用 Ubuntu 22.04 或更新的系统"; exit 1; }

if [ ! -s "$ENV" ]; then
  echo "== 填写阿里云百炼的凭据（key 输入时不显示）"
  read -rsp "DASHSCOPE_API_KEY: " KEY; echo
  read -rp "DASHSCOPE_WORKSPACE_ID: " WORKSPACE; echo
  for value in "$KEY" "$WORKSPACE"; do
    [[ $value =~ ^[A-Za-z0-9._-]+$ ]] || { echo "内容为空或含有多余字符，请重新执行"; exit 1; }
  done
  (umask 077; printf 'DASHSCOPE_API_KEY=%s\nDASHSCOPE_WORKSPACE_ID=%s\n' "$KEY" "$WORKSPACE" > "$ENV")
fi

echo "== 安装后台"
id skyphone >/dev/null 2>&1 || useradd --system --home-dir "$DATA" --shell /usr/sbin/nologin skyphone
install -d -m 755 "$APP"
install -d -m 700 -o skyphone -g skyphone "$DATA"
install -m 644 "$SRC/skyphone_server.py" "$SRC/send_task.py" "$SRC/requirements.txt" "$APP/"
/usr/bin/python3 -m venv "$APP/venv"
"$APP/venv/bin/pip" install -q --disable-pip-version-check -r "$APP/requirements.txt"

cat > /etc/systemd/system/skyphone.service <<UNIT
[Unit]
Description=Skyphone remote task backend
After=network-online.target
Wants=network-online.target

[Service]
User=skyphone
EnvironmentFile=$ENV
ExecStart=$APP/venv/bin/python $APP/skyphone_server.py --public-host $HOST --port $PORT --home $DATA
Restart=always
RestartSec=3
NoNewPrivileges=yes
ProtectSystem=strict
ReadWritePaths=$DATA
ProtectHome=yes
PrivateTmp=yes

[Install]
WantedBy=multi-user.target
UNIT

cat > /usr/local/bin/skyphone-task <<TASK
#!/bin/sh
exec $APP/venv/bin/python $APP/send_task.py --home $DATA --port $PORT "\$@"
TASK
chmod 755 /usr/local/bin/skyphone-task

if command -v ufw >/dev/null && ufw status | grep -q '^Status: active'; then
  echo "== 在系统防火墙放行 TCP $PORT"
  ufw allow "$PORT/tcp" >/dev/null
fi

# Creates the tokens and the certificate on the first run, before the service needs them.
CODE=$(cd "$DATA" && runuser -u skyphone -- "$APP/venv/bin/python" "$APP/skyphone_server.py" \
  --public-host "$HOST" --port "$PORT" --home "$DATA" --pair)

systemctl daemon-reload
systemctl enable -q skyphone
systemctl restart skyphone
for _ in $(seq 20); do skyphone-task --status >/dev/null 2>&1 && break; sleep 0.5; done
skyphone-task --status >/dev/null || { journalctl -u skyphone --no-pager -n 30; echo "启动失败，日志在上面"; exit 1; }

echo
echo "后台已启动。请在云安全组放行 TCP $PORT 入站。"
echo "配对码（等同密码，只粘贴到手机里，不要发给别人）："
echo
echo "$CODE"
echo
echo "手机连上后，用这条命令发任务：  sudo skyphone-task \"打开系统设置\""
