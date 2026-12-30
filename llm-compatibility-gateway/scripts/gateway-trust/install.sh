#!/bin/sh
set -eu
cd "$(dirname "$0")"
test "$(id -u)" = 0
test -d /run/systemd/system
command -v docker >/dev/null
command -v python3 >/dev/null
if [ ! -f GatewayTrust.class ]; then
  javac --release 17 -encoding UTF-8 GatewayTrust.java
fi
dir=/opt/ros21-gateway-trust
install -d -m700 "$dir"
install -m600 GatewayTrust.class sync_gateway.py "$dir/"
cat > /etc/systemd/system/ros21-gateway-trust.service <<'UNIT'
[Unit]
Description=Verify model gateway trust for API and MCP
After=docker.service
[Service]
Type=oneshot
ExecStart=/usr/bin/python3 /opt/ros21-gateway-trust/sync_gateway.py
TimeoutStartSec=240
UMask=0077
UNIT
cat > /etc/systemd/system/ros21-gateway-trust.timer <<'UNIT'
[Unit]
Description=Recheck gateway after certificate renewal or client replacement
[Timer]
OnBootSec=45
OnUnitInactiveSec=90
AccuracySec=10
[Install]
WantedBy=timers.target
UNIT
systemctl daemon-reload
code=0
python3 "$dir/sync_gateway.py" --configure "$@" || code=$?
case "$code" in
  0|2) systemctl enable --now ros21-gateway-trust.timer ;;
  *) exit "$code" ;;
esac
if [ "$code" = 2 ]; then
  echo 'Trust pending or failed. Review the client states above and journalctl -u ros21-gateway-trust.' >&2
fi
exit "$code"
