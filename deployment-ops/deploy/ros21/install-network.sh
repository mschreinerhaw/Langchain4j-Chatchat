#!/bin/sh
set -eu
cd "$(dirname "$0")"
test "$(id -u)" = 0
test -d /run/systemd/system
/usr/bin/python3 -I -c 'import sys; assert sys.version_info >= (3,7)'
sh -n install-network.sh
/usr/bin/python3 -I -c 'import ast; ast.parse(open("ros21.py", encoding="utf-8").read())'
install -d -m 0755 /usr/local/lib/ros21-ops
install -m 0755 ros21.py /usr/local/lib/ros21-ops/ros21.py.new
mv -f /usr/local/lib/ros21-ops/ros21.py.new /usr/local/lib/ros21-ops/ros21.py
install -m 0644 ros21-network.service ros21-network.timer /etc/systemd/system/
systemctl daemon-reload
systemctl enable --now ros21-network.timer
systemctl is-active ros21-network.timer
