#!/usr/bin/env bash
set -euo pipefail
umask 077
cd "$(dirname "$0")"
action=${1:-check}
root=/opt/ros21
case "$action" in
  verify|check|prepare|deploy|install|password) ;;
  *) echo 'Usage: bash install.sh verify|check|prepare|deploy|install|password' >&2; exit 2 ;;
esac
sha256sum -c SHA256SUMS
[[ $action != verify ]] || exit 0
[[ $EUID == 0 && ! -L $root ]] || { echo 'Use root and a physical /opt/ros21 directory' >&2; exit 1; }
run() { bash install-config/install.sh "$1"; }
if [[ $action == password ]]; then run password; exit; fi
command -v python3 >/dev/null
command -v flock >/dev/null
exec 9>/run/ros21-install.lock
flock -n 9
if [[ $action == deploy ]]; then
    cmp release.json "$root/release.json"
    python3 -c 'import json,sys; sys.exit(json.load(open("/opt/ros21/installation.json"))["status"] not in ("PREPARING","BOOTSTRAPPED"))' ||
        { echo "Site already deployed or state invalid" >&2; exit 1; }
else
    if [[ -e $root && ( ! -d $root || -n $(find "$root" -mindepth 1 -maxdepth 1 -print -quit) ) ]]; then
        echo 'Installation directory occupied. Use ops.sh or the matching incremental update.' >&2
        exit 1
    fi
    run check
    [[ $action != check ]] || exit 0
    run load
    run prepare
    ln -s compose.json "$root/docker-compose.json"
    install -m 600 release.json "$root/"
    install -m 700 ops.sh ros21.py scheduler.py "$root/"
    install -D -m 755 install-config/docker-config/cli-plugins/docker-compose "$root/bin/docker-compose"
    [[ $action != prepare ]] || exit 0
fi
export ROS21_NETWORK_MONITOR=1
run deploy
bash "$root/ops.sh" network-repair
sh install-network.sh
bash install-monitor.sh
bash "$root/ops.sh" status
