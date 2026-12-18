#!/bin/sh
set -eu
cd "$(dirname "$0")"
test "$(id -u)" = 0
/usr/bin/python3 -I -c 'import sys; assert sys.version_info >= (3,11)'
getent group deployment-ops >/dev/null || groupadd --system deployment-ops
install -d -m 0755 /usr/local/lib/ros21-ops
install -m 0755 ros21.py /usr/local/lib/ros21-ops/ros21.py
install -m 0644 ros21-ops.socket ros21-ops@.service /etc/systemd/system/
install -d -m 0700 /var/lib/ros21-ops
printf '%s\n' '#!/bin/sh' 'set -eu' 'exec /usr/bin/python3 -I /usr/local/lib/ros21-ops/ros21.py "$@"' > /usr/local/sbin/ros21
chmod 0755 /usr/local/sbin/ros21
systemctl daemon-reload
systemctl enable --now ros21-ops.socket
systemctl is-active ros21-ops.socket
sh install-network.sh
