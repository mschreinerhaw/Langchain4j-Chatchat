#!/usr/bin/env python3
"""Export readable Docker CLI commands and separate private dotenv files."""

import argparse
import os
from pathlib import Path
import re
import runpy
import shlex

launcher = runpy.run_path(str(Path(__file__).with_name("runtime-docker-run.py")))
quote = shlex.quote
ENV_KEY = re.compile(r"[A-Za-z_][A-Za-z0-9_.-]*")
SINGLE_FLAGS = {
    "--privileged", "--read-only", "--init", "--oom-kill-disable", "--publish-all",
    "--no-healthcheck", "--internal", "--ipv6",
}
HEADER = r"""#!/usr/bin/env bash
set -euo pipefail
umask 077

mode=${1:-start}
case "$mode" in start|check) ;; *) echo "Usage: $0 [start|check]" >&2; exit 2;; esac
script_dir=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)
env_dir=${RUNTIME_OS_ENV_DIR:-"$script_dir/env"}
wait_seconds=${RUNTIME_OS_WAIT_SECONDS:-240}
[[ "$wait_seconds" =~ ^[1-9][0-9]{0,4}$ ]] || { echo 'Invalid readiness timeout' >&2; exit 2; }
docker() { command docker --host unix:///var/run/docker.sock "$@"; }
die() { printf '%s\n' "$*" >&2; exit 1; }

private_file() {
  local file=$1 owner permissions
  [[ -f "$file" && ! -L "$file" ]] || die "Missing private environment file: $file"
  read -r owner permissions < <(stat -c '%u %a' -- "$file")
  [[ "$owner" == "$EUID" ]] && (( (8#$permissions & 8#077) == 0 )) ||
    die "Environment file must belong to the launcher user and be mode 0600: $file"
}
check_service() {
  local role=$1 name=$2 digest=$3 current
  private_file "$env_dir/$role.env"
  docker image inspect "$digest" >/dev/null || die "Import required image: $digest"
  if current=$(docker container inspect -f '{{.Image}}' "$name" 2>/dev/null); then
    [[ "$current" == "$digest" ]] || die "Container $name uses a different image"
  fi
}
network_state() {
  docker network inspect -f '{{.Driver}}|{{.Internal}}|{{.EnableIPv6}}|{{range .IPAM.Config}}{{.Subnet}},{{.Gateway}},{{.IPRange}};{{end}}' "$1" 2>/dev/null
}
check_network() {
  local current
  if current=$(network_state "$1"); then
    [[ "$current" == "$2" ]] || die "Existing network does not match deployment: $1"
  fi
}
ready() {
  local name=$1 role=$2 deadline=$((SECONDS+wait_seconds)) state
  while (( SECONDS < deadline )); do
    state=$(docker container inspect -f '{{.State.Status}} {{if .State.Health}}{{.State.Health.Status}}{{else}}healthy{{end}}' "$name")
    case "$state" in
      'running healthy')
        case "$role" in
          daemon)
            if [[ -z ${worker_host:-} ]] || command docker --host "$worker_host" info >/dev/null 2>&1; then return 0; fi ;;
          executor) [[ -z ${executor_socket:-} || -S "$executor_socket" ]] && return 0 ;;
          *) return 0 ;;
        esac ;;
      'exited '*|'dead '*) die "$name exited during startup. Check docker logs." ;;
    esac
    sleep 2
  done
  die "Readiness timed out: $name"
}
ensure_service() {
  local role=$1 name=$2 create=$3 running
  if running=$(docker container inspect -f '{{.State.Running}}' "$name" 2>/dev/null); then
    if [[ "$running" == true ]]; then
      printf 'keep %s %s\n' "$role" "$name"
    else
      printf 'start %s %s\n' "$role" "$name"
      docker start "$name" >/dev/null
    fi
  else
    printf 'run %s %s\n' "$role" "$name"
    "$create" >/dev/null
  fi
  ready "$name" "$role"
  if [[ "$role" == daemon && -n ${worker_host:-} ]]; then
    local image
    for image in "${worker_images[@]}"; do
      if ! command docker --host "$worker_host" image inspect "$image" >/dev/null 2>&1; then
        docker image save "$image" | command docker --host "$worker_host" image load >/dev/null
      fi
    done
    if (( ${#worker_images[@]} == 3 )); then
      local digest expected=""
      for image in "${worker_images[@]:1}"; do
        digest=$(command docker --host "$worker_host" run --rm --network none --read-only --cap-drop ALL --security-opt no-new-privileges --entrypoint python "$image" -IB -c "$report_probe") || die "Offline SDK probe failed for $image"
        [[ "$digest" =~ ^[a-f0-9]{64}$ && "${expected:-$digest}" == "$digest" ]] || die "Incompatible Worker and Shell ECharts builds"
        expected=$digest
      done
    fi
  fi
}
"""


def network_signature(network):
    config = (network.get("IPAM") or {}).get("Config") or []
    prefix = f"{network['Driver']}|{str(network['Internal']).lower()}|{str(network['EnableIPv6']).lower()}|"
    return prefix + "".join(f"{c.get('Subnet', '')},{c.get('Gateway', '')},{c.get('IPRange', '')};" for c in config)


def format_command(argv, first):
    lines = [first]
    index = 0
    while index < len(argv):
        arg = argv[index]
        if arg.startswith("sha256:") and first.startswith("docker run -d"):
            lines.append(" ".join(map(quote, argv[index:])))
            break
        if arg.startswith("--") and arg not in SINGLE_FLAGS:
            lines.append(quote(arg) + " " + quote(argv[index + 1]))
            index += 2
        else:
            lines.append(quote(arg))
            index += 1
    return " \\\n  ".join(lines)


def export(manifest, destination, env_dir, standby=None):
    if manifest.get("version") != 1 or not manifest["services"]:
        raise ValueError("Expected a non-empty version-1 deployment manifest")
    if standby and (not launcher["NAME"].fullmatch(standby)
                    or [s["role"] for s in manifest["services"]] != ["executor", "broker", "recovery"]):
        raise ValueError("Standby export requires the ordered executor, broker and recovery roles")
    header = HEADER.replace("start|check", "start|check|remove") if standby else HEADER
    blocks, checks, starts, env_files = [header], [], [], {}
    native = manifest.get("native")
    if native:
        config = launcher["read_private"](Path(native["executor_config"]))
        # Export checks independent of the current deployment's daemon/container status.
        mounts = [config["workersRoot"], *native.get("standby_mounts", [])]
        images = launcher["native_config"](native)
        blocks.append(f"worker_host={quote('unix://' + native['socket'])}")
        blocks.append(f"executor_socket={quote(config['socketPath'])}")
        blocks.append("worker_images=(" + " ".join(map(quote, images)) + ")")
        if len(images) == 3:
            blocks.append("report_probe=" + quote(launcher["REPORT_PROBE"]))
        checks.extend(f"test -d {quote(path)} || die {quote('Missing Worker directory: ' + path)}" for path in mounts)
    for name, network in manifest["networks"].items():
        signature = quote(network_signature(network))
        checks.append(f"check_network {quote(name)} {signature}")
        command = format_command(launcher["net_args"](name, network)[2:], "docker network create")
        starts.append(f"if ! network_state {quote(name)} >/dev/null; then\n  {command.replace(chr(10), chr(10) + '  ')}\nfi")
    for index, service in enumerate(manifest["services"], start=1):
        role, name, digest = (service[key] for key in ("role", "name", "image"))
        if not launcher["NAME"].fullmatch(role) or role in env_files:
            raise ValueError("Service roles must be unique safe file names")
        argv, env = launcher["run_args"](service, include_env=False)
        if any(not ENV_KEY.fullmatch(key) or any(char in value for char in ("\r", "\n", "\0")) for key, value in env.items()):
            raise ValueError(f"{role}: environment cannot be represented in a Docker dotenv file")
        env_files[role] = "".join(f"{key}={value}\n" for key, value in env.items())
        if standby:
            argv[2:2] = ["--label", "runtime-os.standby=" + standby]
        command = format_command(argv[2:], 'docker run -d \\\n  --env-file "$env_dir/' + role + '.env"')
        create = f"run_container_{index}"
        blocks.append(f"# {role} — {name}\n{create}() {{\n  {command.replace(chr(10), chr(10) + '  ')}\n}}")
        checks.append(f"check_service {quote(role)} {quote(name)} {quote(digest)}")
        for mount in service["mounts"]:
            if mount["Type"] == "bind":
                src = mount["Source"]
                checks.append(f"[[ -e {quote(src)} ]] || die {quote('Missing bind path: ' + src)}")
            elif mount["Type"] == "volume":
                vol = mount["Name"]
                checks.append(f"docker volume inspect {quote(vol)} >/dev/null || die {quote('Missing existing volume: ' + vol)}")
        starts.append(f"ensure_service {quote(role)} {quote(name)} {create}")
    if standby:
        names = " ".join(quote(s["name"]) for s in manifest["services"])
        blocks.append(f"""if [[ "$mode" == remove ]]; then
  owned=()
  for name in {names}; do
    if label=$(docker container inspect -f '{{{{index .Config.Labels "runtime-os.standby"}}}}' "$name" 2>/dev/null); then
      [[ "$label" == {quote(standby)} ]] || die "Container outside standby project: $name"
      owned+=("$name")
    fi
  done
  if (( ${{#owned[@]}} )); then
    docker stop "${{owned[@]}}"
    docker rm "${{owned[@]}}"
  fi
  exit 0
fi""")
    # Create all networks before starting any container, even if the first role uses bridge.
    blocks.append("docker info >/dev/null\n" + "\n".join(dict.fromkeys(checks)))
    blocks.append('if [[ "$mode" == check ]]; then printf "%s\\n" "Deployment prerequisites passed"; exit 0; fi')
    blocks.extend(starts)
    env_dir.mkdir(mode=0o700, parents=False)
    for role, contents in env_files.items():
        write_new(env_dir / f"{role}.env", contents, 0o600)
    write_new(destination, "\n\n".join(blocks) + "\n", 0o755)


def write_new(path, contents, mode):
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, mode),
                   "w", encoding="utf-8", newline="\n") as file:
        file.write(contents)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("manifest", type=Path)
    parser.add_argument("script", type=Path)
    parser.add_argument("--env-dir", type=Path)
    parser.add_argument("--standby", metavar="PROJECT")
    args = parser.parse_args()
    try:
        if args.script.exists():
            raise ValueError("Select a new output script path")
        export(launcher["read_private"](args.manifest), args.script, args.env_dir or args.script.parent / "env", args.standby)
    except (ValueError, KeyError, OSError) as error:
        parser.exit(1, str(error) + "\n")


if __name__ == "__main__":
    main()
