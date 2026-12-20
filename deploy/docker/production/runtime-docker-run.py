#!/usr/bin/env python3
"""Capture and start a Runtime OS deployment using the local Docker CLI."""

import argparse
import csv
from decimal import Decimal
import io
import json
import os
from pathlib import Path
import re
import shutil
import socket
import stat
import subprocess
import sys
import time

PRODUCTION = {
    "database": "postgresql18",
    "search": "opensearch-node",
    "storage": "silo",
    "redis": "runtime-os-source-production-redis-1",
    "temporal-database": "runtime-os-source-production-temporal-postgresql-1",
    "temporal": "runtime-os-source-production-temporal-1",
    "daemon": "runtime-os-recovery-6be-dedicated",
    "executor": "runtime-os-native-recovery-6be-executor-1",
    "broker": "runtime-os-native-recovery-6be-broker-1",
    "recovery": "runtime-os-native-recovery-6be-recovery-1",
    "news": "runtime-os-app-stage-news-1",
    "mcp": "runtime-os-app-stage-mcp-1",
    "frontend": "runtime-os-source-production-frontend-resource-hub-1",
    "api": "runtime-os-app-stage-api-1",
    "gateway": "runtime-os-source-production-gateway-1",
}
BUILTIN = {"bridge", "host", "none"}
NATIVE = {
    "socket": "/mnt/disk01/ros21-nat/run/docker.sock",
    "executor_config": "/opt/runtime-os/p18-d736e9f/open/executor.json",
}
NAME = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]*")
DIGEST = re.compile(r"sha256:[a-f0-9]{64}")
DOCKER = shutil.which("docker")
HOST = "unix:///var/run/docker.sock"


def docker(*args, host=HOST, env=None, check=True):
    result = subprocess.run(
        [DOCKER, "--host", host, *args], capture_output=True, text=True, env=env, check=False
    )
    if result.returncode and check:
        # Docker errors can include expanded configuration or command arguments.
        raise ValueError(f"Docker {args[0]} failed (exit {result.returncode})")
    return result


def inspect(kind, name, *, missing=False):
    result = docker(kind, "inspect", name, check=not missing)
    return json.loads(result.stdout)[0] if result.returncode == 0 else None


def capture(names, native):
    services = []
    networks = {}
    for role, name in names.items():
        item = inspect("container", name)
        for net in item["NetworkSettings"]["Networks"]:
            if net not in BUILTIN and net not in networks:
                raw = inspect("network", net)
                networks[net] = {k: raw[k] for k in ("Driver", "Internal", "EnableIPv6", "IPAM", "Options")}
        services.append({
            "role": role,
            "name": name,
            "image": item["Image"],
            "config": item["Config"],
            "host": item["HostConfig"],
            "mounts": item["Mounts"],
            "networks": {
                net: {k: endpoint.get(k) for k in ("Aliases", "IPAMConfig")}
                for net, endpoint in item["NetworkSettings"]["Networks"].items()
            },
        })
    return {"version": 1, "networks": networks, "services": services, "native": native}


def option(argv, flag, values):
    for value in values:
        argv.extend((flag, str(value)))


def net_identity(net):
    ipam = net.get("IPAM") or {}
    return (
        net["Driver"], net["Internal"], net["EnableIPv6"], net.get("Options") or {},
        ipam.get("Driver"), ipam.get("Options") or {},
        sorted(tuple(sorted(block.items())) for block in ipam.get("Config") or []),
    )


def net_args(name, net):
    if not NAME.fullmatch(name) or name in BUILTIN or net["Driver"] != "bridge":
        raise ValueError(f"Unsupported network definition for {name}")
    argv = ["network", "create", "--driver", "bridge"]
    if net["Internal"]:
        argv.append("--internal")
    if net["EnableIPv6"]:
        argv.append("--ipv6")
    option(argv, "--opt", (f"{k}={v}" for k, v in (net.get("Options") or {}).items()))
    ipam = net.get("IPAM") or {}
    if ipam.get("Driver"):
        argv.extend(("--ipam-driver", ipam["Driver"]))
    option(argv, "--ipam-opt", (f"{k}={v}" for k, v in (ipam.get("Options") or {}).items()))
    for block in ipam.get("Config") or []:
        for field, flag in (("Subnet", "--subnet"), ("IPRange", "--ip-range"), ("Gateway", "--gateway")):
            if block.get(field):
                argv.extend((flag, block[field]))
        option(argv, "--aux-address", (f"{k}={v}" for k, v in (block.get("AuxiliaryAddresses") or {}).items()))
    return argv + [name]


def csv_option(fields):
    buf = io.StringIO()
    csv.writer(buf, lineterminator="").writerow(fields)
    return buf.getvalue()


def configured_mounts(service):
    definitions = {m["Target"]: m for m in service["host"].get("Mounts") or []}
    short = {}
    for text in service["host"].get("Binds") or []:
        parts = text.split(":")
        if len(parts) not in (2, 3):
            raise ValueError(f"Unsupported mount for {service['name']}")
        short[parts[1]] = text
    for m in service["mounts"]:
        kind, target = m["Type"], m["Destination"]
        definition = definitions.get(target, {})
        if kind == "tmpfs":
            continue  # HostConfig.Tmpfs is emitted separately.
        if kind not in {"bind", "volume"}:
            raise ValueError(f"Unsupported mount type in {service['name']}: {kind}")
        source = m["Source"] if kind == "bind" else m["Name"]
        if kind == "bind" and not Path(source).exists():
            raise ValueError(f"Missing bind path for {service['name']}: {source}")
        if target in short and kind == "bind":
            yield "--volume", short[target]
            continue
        fields = [f"type={kind}", f"source={source}", f"target={target}"]
        if not m["RW"]:
            fields.append("readonly")
        if kind == "volume":
            if (definition.get("VolumeOptions") or {}).get("NoCopy"):
                fields.append("volume-nocopy")
        else:
            if m.get("Propagation") not in (None, "", "rprivate"):
                fields.append(f"bind-propagation={m['Propagation']}")
            bind = definition.get("BindOptions") or {}
            if bind.get("NonRecursive"):
                fields.append("bind-recursive=disabled")
            if bind.get("ReadOnlyNonRecursive") or bind.get("ReadOnlyForceRecursive"):
                raise ValueError(f"Review recursive read-only mount for {service['name']}")
        yield "--mount", csv_option(fields)


def run_args(service, *, include_env=True):
    c, h = service["config"], service["host"]
    name, digest = service["name"], service["image"]
    if not NAME.fullmatch(name) or not DIGEST.fullmatch(digest):
        raise ValueError("Container names and immutable image IDs are required")
    result = ["run", "-d", "--name", name, "--pull", "never"]
    for field, flag in (
        ("Privileged", "--privileged"), ("ReadonlyRootfs", "--read-only"), ("Init", "--init"),
        ("OomKillDisable", "--oom-kill-disable"), ("PublishAllPorts", "--publish-all"),
    ):
        if h.get(field):
            result.append(flag)
    for field, flag in (
        ("PidMode", "--pid"), ("IpcMode", "--ipc"), ("CgroupnsMode", "--cgroupns"),
        ("Runtime", "--runtime"), ("Memory", "--memory"), ("MemorySwap", "--memory-swap"),
        ("MemoryReservation", "--memory-reservation"), ("PidsLimit", "--pids-limit"),
        ("ShmSize", "--shm-size"), ("CpusetCpus", "--cpuset-cpus"),
        ("CpuShares", "--cpu-shares"), ("CpuQuota", "--cpu-quota"), ("CpuPeriod", "--cpu-period"),
        ("OomScoreAdj", "--oom-score-adj"),
    ):
        if h.get(field):
            result.extend((flag, str(h[field])))
    if h.get("NanoCpus"):
        result.extend(("--cpus", format(Decimal(h["NanoCpus"]) / 10**9, "f")))
    for field, flag in (
        ("CapAdd", "--cap-add"), ("CapDrop", "--cap-drop"), ("SecurityOpt", "--security-opt"),
        ("ExtraHosts", "--add-host"), ("GroupAdd", "--group-add"), ("Dns", "--dns"),
        ("DnsSearch", "--dns-search"), ("DnsOptions", "--dns-option"),
    ):
        option(result, flag, h.get(field) or [])
    option(result, "--ulimit", (f"{u['Name']}={u['Soft']}:{u['Hard']}" for u in h.get("Ulimits") or []))
    option(result, "--sysctl", (f"{k}={v}" for k, v in (h.get("Sysctls") or {}).items()))
    option(result, "--tmpfs", (f"{k}:{v}" if v else k for k, v in (h.get("Tmpfs") or {}).items()))
    for m in h.get("Devices") or []:
        result.extend(("--device", f"{m['PathOnHost']}:{m['PathInContainer']}:{m['CgroupPermissions']}"))
    policy = h.get("RestartPolicy") or {}
    restart = policy.get("Name") or "no"
    if restart == "on-failure" and policy.get("MaximumRetryCount"):
        restart += f":{policy['MaximumRetryCount']}"
    result.extend(("--restart", restart))
    logging = h.get("LogConfig") or {}
    if logging.get("Type"):
        result.extend(("--log-driver", logging["Type"]))
    option(result, "--log-opt", (f"{k}={v}" for k, v in (logging.get("Config") or {}).items()))
    for container_port, bindings in (h.get("PortBindings") or {}).items():
        for port in bindings or []:
            address = port["HostIp"]
            if ":" in address:
                address = f"[{address}]"
            prefix = address + ":" if address else ""
            result.extend(("--publish", f"{prefix}{port['HostPort']}:{container_port}"))
    for flag, mount in configured_mounts(service):
        result.extend((flag, mount))
    for net, endpoint in service["networks"].items():
        if not NAME.fullmatch(net):
            raise ValueError("Invalid network name")
        fields = [f"name={net}"]
        if net not in BUILTIN:
            fields.extend(f"alias={a}" for a in sorted(set(endpoint.get("Aliases") or [])) if a != name)
            ipam = endpoint.get("IPAMConfig") or {}
            fields.extend(f"{key}={ipam[field]}" for key, field in (("ip", "IPv4Address"), ("ip6", "IPv6Address"))
                          if ipam.get(field))
        result.extend(("--network", net if len(fields) == 1 else csv_option(fields)))
    for field, flag in (
        ("User", "--user"), ("WorkingDir", "--workdir"),
        ("StopSignal", "--stop-signal"), ("StopTimeout", "--stop-timeout"),
    ):
        if c.get(field) is not None and c[field] != "":
            result.extend((flag, str(c[field])))
    if c.get("Hostname") and not re.fullmatch(r"[0-9a-f]{12}", c["Hostname"]):
        result.extend(("--hostname", c["Hostname"]))
    health = c.get("Healthcheck") or {}
    health_test = health.get("Test") or []
    if health_test and health_test[0] == "NONE":
        result.append("--no-healthcheck")
    elif health_test and health_test[0] in {"CMD", "CMD-SHELL"}:
        from shlex import join
        cmd = health_test[1] if health_test[0] == "CMD-SHELL" else "exec " + join(health_test[1:])
        result.extend(("--health-cmd", cmd))
        for field, flag in (
            ("Interval", "--health-interval"), ("Timeout", "--health-timeout"),
            ("StartPeriod", "--health-start-period"), ("StartInterval", "--health-start-interval"),
        ):
            if health.get(field):
                result.extend((flag, f"{health[field]}ns"))
        if health.get("Retries"):
            result.extend(("--health-retries", str(health["Retries"])))
    env = dict(pair.split("=", 1) for pair in c.get("Env") or [])
    if include_env:
        option(result, "--env", env)
    entry = c.get("Entrypoint") or []
    result.extend(("--entrypoint", entry[0] if entry else ""))
    # A CLI entrypoint override clears the image CMD. Restore the actual argument vector explicitly.
    return result + [digest, *entry[1:], *(c.get("Cmd") or [])], env


def wait_for(service, seconds, check=None):
    name = service["name"]
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        state = inspect("container", name)["State"]
        if state.get("Running") and not state.get("Restarting"):
            if state.get("Health", {}).get("Status", "healthy") == "healthy":
                if not check or check():
                    return
        if state["Status"] in {"dead", "exited"}:
            raise ValueError(f"{name} stopped during startup. Inspect its logs.")
        time.sleep(2)
    raise ValueError(f"{name} readiness timed out. Inspect its logs.")


def native_config(native):
    config = json.loads(Path(native["executor_config"]).read_text())
    root = Path(config["workersRoot"])
    if (not root.is_absolute() or not root.is_dir() or root.resolve() != root
            or str(root) != config.get("hostWorkersRoot")
            or type(config.get("maxWorkers")) is not int or config["maxWorkers"] < 1):
        raise ValueError("Invalid OpenCode workspace directory or Worker capacity")
    for standby in native.get("standby_mounts", []):
        path = Path(standby)
        if not path.is_absolute() or not path.is_dir() or path.resolve() != path:
            raise ValueError(f"OpenCode standby directory unavailable: {standby}")
    images = [config[key] for key in ("workerImage", "openCodeWorkerImage")]
    if config.get("ociShell"):
        images.append(config["ociShell"]["image"])
    if not all(DIGEST.fullmatch(x) for x in images):
        raise ValueError("Native Worker images must be pinned by image ID")
    return images


REPORT_PROBE = (
    "import hashlib; from analysis_sdk import Report, charts; "
    "r = Report('offline'); r.columns(charts.bar({'x':[1],'y':[2]}, 'x', 'y')); "
    "assert charts.echarts_script() in r.render(); "
    "print(hashlib.sha256(charts.echarts_js().encode()).hexdigest())"
)


def verify_report_images(host, worker, shell):
    """Probe the actual pinned images, including previously cached Shell images."""
    hashes = []
    for role, image in (("OpenCode Worker", worker), ("OCI Shell", shell)):
        result = docker("run", "--rm", "--network", "none", "--read-only", "--cap-drop", "ALL",
                        "--security-opt", "no-new-privileges", "--entrypoint", "python",
                        image, "-IB", "-c", REPORT_PROBE, host=host, check=False)
        digest = result.stdout.strip()
        if result.returncode or not re.fullmatch(r"[a-f0-9]{64}", digest):
            raise ValueError(f"{role} failed the offline analysis_sdk.Report/charts probe")
        hashes.append(digest)
    if hashes[0] != hashes[1]:
        raise ValueError("OpenCode Worker and OCI Shell contain different offline ECharts builds")


def seed_native(native, images):
    host = "unix://" + native["socket"]
    for digest in images:
        if docker("image", "inspect", digest, host=host, check=False).returncode:
            save = subprocess.Popen([DOCKER, "--host", HOST, "image", "save", digest], stdout=subprocess.PIPE)
            with save.stdout:
                load = subprocess.run([DOCKER, "--host", host, "image", "load"],
                                      stdin=save.stdout, stdout=subprocess.DEVNULL)
            if save.wait() or load.returncode:
                raise ValueError("Could not seed the dedicated Worker daemon")
        docker("image", "inspect", digest, host=host)
    if len(images) == 3:
        verify_report_images(host, images[1], images[2])


def executor_ready(native):
    config = json.loads(Path(native["executor_config"]).read_text())
    try:
        with socket.socket(socket.AF_UNIX) as listener:
            listener.settimeout(2)
            listener.connect(config["socketPath"])
        return True
    except OSError:
        return False


def preflight(manifest):
    if manifest["version"] != 1:
        raise ValueError("Unsupported deployment manifest version")
    if not manifest["services"]:
        raise ValueError("No services specified")
    names = [service["name"] for service in manifest["services"]]
    roles = [service["role"] for service in manifest["services"]]
    if len(set(names)) != len(names) or len(set(roles)) != len(roles):
        raise ValueError("Container names and roles must be unique")
    networks = []
    for name, definition in manifest["networks"].items():
        argv = net_args(name, definition)
        current = inspect("network", name, missing=True)
        if current and net_identity(definition) != net_identity(current):
            raise ValueError(f"Existing Docker network differs from manifest: {name}")
        if not current:
            networks.append(argv)
    commands = []
    for service in manifest["services"]:
        argv, env = run_args(service)
        missing = set(service["networks"]) - BUILTIN - manifest["networks"].keys()
        if missing:
            raise ValueError(f"Undefined network for {service['name']}")
        current = inspect("container", service["name"], missing=True)
        if current and current["Image"] != service["image"]:
            raise ValueError(f"Existing container uses a different image: {service['name']}")
        if current and service["role"] == "daemon":
            required = set((manifest.get("native") or {}).get("standby_mounts", []))
            bound = {m["Destination"] for m in current["Mounts"]
                     if m["Type"] == "bind" and m["RW"] and m["Source"] == m["Destination"]}
            if not required <= bound:
                raise ValueError("Recreate the dedicated Docker daemon with the registered standby mount")
        inspect("image", service["image"])
        for mount in service["mounts"]:
            if mount["Type"] == "volume":
                inspect("volume", mount["Name"])
        commands.append((service, argv, env, current))
    native = manifest.get("native")
    images = native_config(native) if native else []
    if native and ("daemon" not in roles or "executor" not in roles or roles.index("daemon") >= roles.index("executor")):
        raise ValueError("The dedicated daemon must start before the executor")
    for digest in images:
        inspect("image", digest)
    return networks, commands, images


def startup(manifest, apply, seconds):
    networks, commands, images = preflight(manifest)
    for argv in networks:
        print(f"create network {argv[-1]}", flush=True)
        if apply:
            docker(*argv)
    for service, argv, env, current in commands:
        name = service["name"]
        action = "run" if not current else "keep" if current["State"].get("Running") else "start"
        print(f"{action} {service['role']} {name} {service['image']}", flush=True)
        if not apply:
            continue
        if action == "run":
            docker(*argv, env={**os.environ, **env})
        elif action == "start":
            docker("start", name)
        native = manifest.get("native")
        if native and service["role"] == "daemon":
            host = "unix://" + native["socket"]
            wait_for(service, seconds, lambda: docker("info", host=host, check=False).returncode == 0)
            seed_native(native, images)
        elif native and service["role"] == "executor":
            wait_for(service, seconds, lambda: executor_ready(native))
        else:
            wait_for(service, seconds)


def read_private(path):
    stat_mode = path.stat().st_mode
    if path.is_symlink() or not stat.S_ISREG(stat_mode) or stat_mode & 0o077:
        raise ValueError("Store the manifest as a regular private file with mode 0600")
    return json.loads(path.read_text())


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    sub = cli.add_subparsers(dest="action", required=True)
    export = sub.add_parser("capture")
    export.add_argument("manifest", type=Path)
    export.add_argument("--role", action="append", default=[], metavar="ROLE=CONTAINER",
                        help="Override the standard 18100 profile with ordered, explicit roles")
    for action in ("plan", "up", "status"):
        parser = sub.add_parser(action)
        parser.add_argument("manifest", type=Path)
        if action == "up":
            parser.add_argument("--wait-seconds", type=int, default=240)
    args = cli.parse_args()
    if not DOCKER:
        cli.error("Docker CLI is not installed")
    try:
        if args.action == "capture":
            names = dict(role.split("=", 1) for role in args.role) if args.role else PRODUCTION
            manifest = capture(names, None if args.role else NATIVE)
            with os.fdopen(os.open(args.manifest, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as file:
                json.dump(manifest, file, indent=2)
                file.write("\n")
            print(f"Saved {len(names)} roles to {args.manifest}")
        else:
            manifest = read_private(args.manifest)
            if args.action == "status":
                for service in manifest["services"]:
                    current = inspect("container", service["name"], missing=True)
                    state = current["State"] if current else {}
                    health = state.get("Health", {}).get("Status", "-")
                    print(f"{service['role']} {service['name']} {state.get('Status','missing')} {health}")
            else:
                startup(manifest, args.action == "up", getattr(args, "wait_seconds", 240))
    except (ValueError, KeyError, OSError) as e:
        cli.exit(1, f"{e}\n")


if __name__ == "__main__":
    main()
