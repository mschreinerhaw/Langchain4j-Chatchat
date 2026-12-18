#!/usr/bin/env bash
set -euo pipefail
umask 077
cd /opt/ros21
[[ $EUID == 0 && -f installation.json && -f compose.json ]] || exit 1
export DOCKER_HOST=unix:///var/run/docker.sock ROS21_ROOT="$PWD"
unset DOCKER_CONTEXT COMPOSE_FILE COMPOSE_PROJECT_NAME
if [[ -f /etc/ros21-ops.env ]] && grep -Eq '^[[:space:]]*ROS21_ROOT=' /etc/ros21-ops.env; then
    grep -Fxq 'ROS21_ROOT=/opt/ros21' /etc/ros21-ops.env || { echo 'Different ops site configured' >&2; exit 1; }
fi
dc() { ./bin/docker-compose --project-directory "$PWD" -f compose.json "$@"; }
case "${1:-status}" in
    status) dc ps -a ;;
    scheduler) python3 -I scheduler.py ;;
    check) dc --profile '*' config --quiet; python3 ros21.py inspect ;;
    logs)
        shift
        for name in "$@"; do
            [[ $name =~ ^[a-z0-9][a-z0-9-]*$ ]] && dc config --services | grep -Fx "$name" >/dev/null || exit 2
        done
        dc logs --tail 150 "$@" ;;
    start|stop|restart|network-check|network-repair) python3 ros21.py "$1" ;;
    stage)
        [[ $# == 3 && $2 == /* ]] || { echo 'Use stage /absolute/hotfix.tar.gz SHA256' >&2; exit 2; }
        python3 ros21.py stage "$2" "$3" ;;
    update-check|update-apply|update-rollback) python3 ros21.py "${1#update-}" ;;
    disk) df -h . "$(docker info --format '{{.DockerRootDir}}')"; docker system df ;;
    *) echo 'Usage: bash ops.sh status|check|scheduler|network-check|network-repair|logs [service...]|disk|start|stop|restart|stage|update-check|update-apply|update-rollback' >&2; exit 2 ;;
esac
