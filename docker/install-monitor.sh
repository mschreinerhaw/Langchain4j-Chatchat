#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
[[ $EUID == 0 && -d /run/systemd/system ]]
command -v nsenter >/dev/null
root=/opt/ros21
dest=$root/config/api/runtime-switches
config=/etc/ros21/network-monitor.json
install -d -m 0755 /usr/local/lib/ros21-ops
mkdir -p /etc/ros21
export DOCKER_HOST=unix:///var/run/docker.sock
unset DOCKER_CONTEXT
if [[ ${1:-} == prepare ]]; then
    python3 -I network_monitor.py --prepare-mount "$root"
    echo 'Compose 已检查。挂载变更需在维护窗口按站点部署流程重建 API 和共享其网络的容器。'
    exit 0
fi
[[ $# == 0 ]] || exit 2
if [[ ! -e $config ]]; then
    (umask 077; set -C; echo '{}' > "$config")
fi
api=$(python3 -I network_monitor.py --api "$config")
mount=$(docker inspect --type container --format '{{range .Mounts}}{{if eq .Destination "/run/ros-runtime-switches"}}{{.Source}}:{{.RW}}{{end}}{{end}}' "$api")
if [[ $mount != "$dest:false" ]]; then
    echo 'API 缺少只读挂载。请核对部署目录，备份 compose.json，在维护窗口执行 bash install-monitor.sh prepare 并按站点流程重新部署后再安装监控。' >&2
    exit 1
fi
install -m 0644 network_monitor.py /usr/local/lib/ros21-ops/network_monitor.py.new
mv -f /usr/local/lib/ros21-ops/network_monitor.py.new /usr/local/lib/ros21-ops/network_monitor.py
install -m 0644 ros21-network-monitor.{timer,service} /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now ros21-network-monitor.timer
systemctl start ros21-network-monitor.service
systemctl is-active ros21-network-monitor.timer
test -s "$dest/network-monitor.json"
