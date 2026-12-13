#!/usr/bin/env bash
set -euo pipefail

directory=/opt/ros21/config/api/runtime-switches
flag="$directory/open-code-oci-shell"

case "${1:-status}" in
  status)
    if [[ -f "$flag" ]] && [[ "$(cat "$flag")" == on ]]; then
      printf '%s\n' 'OpenCode OCI Shell: on for new eligible tasks'
    else
      printf '%s\n' 'OpenCode OCI Shell: off for new eligible tasks'
    fi
    ;;
  on|off)
    test "$(id -u)" = 0
    test -d "$directory" && test ! -L "$directory"
    pending=$(mktemp "$directory/.open-code-oci-shell.XXXXXX")
    trap 'rm -f -- "$pending"' EXIT
    printf '%s\n' "$1" > "$pending"
    chmod 0644 "$pending"
    mv -f -- "$pending" "$flag"
    printf 'OpenCode OCI Shell: %s for new eligible tasks\n' "$1"
    ;;
  *)
    printf '%s\n' "Usage: $0 {on|off|status}" >&2
    exit 2
    ;;
esac
