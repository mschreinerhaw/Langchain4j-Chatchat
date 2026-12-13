#!/usr/bin/env python3
"""Restore a single Temporal OpenCode standby from a trusted primary deployment."""

import argparse
import json
import os
from pathlib import Path
import re
import secrets
import stat
import subprocess
import tempfile


def run(*command):
    return subprocess.check_output(command, text=True).strip()


def read(path):
    return json.loads(path.read_text())


def write(path, text, mode=0o600):
    previous = path.stat() if path.exists() else None
    with tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False) as file:
        temporary = Path(file.name)
        try:
            file.write(text)
            os.fchmod(file.fileno(), mode)
            if previous:
                os.fchown(file.fileno(), previous.st_uid, previous.st_gid)
            file.flush()
            os.fsync(file.fileno())
            temporary.replace(path)
        finally:
            temporary.unlink(missing_ok=True)


def document(path, data):
    write(path, json.dumps(data, indent=2) + "\n")


def relocate(value, source, destination):
    if isinstance(value, str):
        return re.sub(re.escape(str(source)) + r"(?=/|:|$)", str(destination), value)
    if isinstance(value, list):
        return [relocate(item, source, destination) for item in value]
    if isinstance(value, dict):
        return {key: relocate(item, source, destination) for key, item in value.items()}
    return value


def java_configuration(data, args):
    nodes = data.setdefault("nodes", {})
    default = data.get("defaultNodeId", "default")
    primary = data.get("openCodeNodeId")
    if primary is None:
        primary = "opencode-primary"
        current = {"endpoint": data["endpoint"], "recoveryEndpoint": data["recoveryNodes"][default]}
        if primary in nodes and nodes[primary] != current:
            raise ValueError("The primary OpenCode node ID is already assigned")
        nodes[primary] = current
        data["openCodeNodeId"] = primary
    if args.project in (default, primary):
        raise ValueError("Standby node ID conflicts with an existing primary")
    standby = {"endpoint": args.java_endpoint,
               "recoveryEndpoint": f"http://{args.project}-recovery:18362"}
    elastic = data.setdefault("elasticOpenCodeNodes", {})
    if args.project in nodes and (nodes[args.project] != standby or args.project not in elastic):
        raise ValueError("The standby node ID is already assigned")
    nodes[args.project] = standby
    elastic[args.project] = args.java_demand
    return data


def register_daemon_mount(manifest, worker_mount):
    target = str(worker_mount)
    daemon = next(service for service in manifest["services"] if service["role"] == "daemon")
    configured = next((mount for mount in daemon["mounts"] if mount["Destination"] == target), None)
    if configured is None:
        daemon["mounts"].append({"Type": "bind", "Source": target, "Destination": target,
                                 "RW": True, "Propagation": "rprivate"})
    elif configured["Type"] != "bind" or configured["Source"] != target or not configured["RW"]:
        raise ValueError("The dedicated Docker standby bind conflicts with an existing mount")
    mounts = manifest["native"].setdefault("standby_mounts", [])
    if target not in mounts:
        mounts.append(target)
    return manifest


def configure(args):
    root, source = args.root.resolve(), args.primary.resolve()
    storage, demand = args.storage.resolve(), args.demand.resolve()
    if root == source or source in root.parents or not args.project or not re.fullmatch(r"[a-z0-9][a-z0-9-]{1,43}", args.project):
        raise ValueError("Select an independent standby directory and Compose project")
    for path in (root, source, storage, demand):
        if not re.fullmatch(r"/[A-Za-z0-9_./-]+", str(path)):
            raise ValueError("Deployment paths must be absolute and contain no spaces or shell arguments")

    primary_broker, primary_executor, primary_compose = (
        read(source / name) for name in ("broker.json", "executor.json", "compose.json")
    )
    if set(primary_compose["services"]) != {"broker", "executor", "recovery"} or args.port == primary_broker["port"]:
        raise ValueError("A separate standby port and the primary three-service Compose layout are required")
    if primary_executor["daemonMode"] != "dedicated-rootful" or primary_executor["maxWorkers"] != 1:
        raise ValueError("Expected an independently pinned Docker daemon and one Worker per node")
    if not re.fullmatch(r"sha256:[a-f0-9]{64}", primary_executor["openCodeWorkerImage"]):
        raise ValueError("The OpenCode Worker image must be pinned by digest")
    daemon = "unix://" + primary_executor["dockerSocket"]
    if run("docker", "--host", daemon, "info", "--format", "{{.ID}}") != primary_executor["expectedDaemonId"]:
        raise ValueError("Dedicated Docker daemon does not match the primary policy")

    for directory in (root, root / "control", root / "state", root / "worker-mount"):
        directory.mkdir(mode=0o700, parents=True, exist_ok=True)
        if directory.stat().st_uid != 0 or directory.stat().st_mode & 0o022:
            raise ValueError(f"Expected a root-owned deployment directory: {directory}")
    storage.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    quota = primary_executor["workerStorage"]["maxBytes"]
    if not storage.exists():
        with storage.open("xb") as file:
            file.truncate(quota)
        run("mkfs.ext4", "-q", "-m", "0", str(storage))
    if not storage.is_file() or storage.stat().st_size != quota or run("blkid", "-p", "-s", "TYPE", "-o", "value", str(storage)) != "ext4":
        raise ValueError("Standby disk image does not match the primary Worker capacity policy")
    storage.chmod(0o600)

    if not demand.exists():
        fd = os.open(demand, os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW, 0o640)
        try:
            os.fchown(fd, args.api_uid, args.api_uid)
            os.utime(fd, (1, 1))
        finally:
            os.close(fd)
    marker = demand.lstat()
    if not stat.S_ISREG(marker.st_mode) or marker.st_size or marker.st_uid != args.api_uid:
        raise ValueError("Demand marker must be an empty regular file owned by Java's UID")

    broker, executor, compose = (relocate(data, source, root) for data in (primary_broker, primary_executor, primary_compose))
    saved = root / "executor.json"
    identity = read(saved) if saved.exists() else {
        "apiToken": secrets.token_hex(32), "ownershipKey": secrets.token_hex(32), "instanceId": args.project,
    }
    for key in ("apiToken", "ownershipKey", "instanceId"):
        executor[key] = identity[key]
    if executor["instanceId"] == primary_executor["instanceId"]:
        raise ValueError("Standby Executor ID cannot match the primary")
    worker_mount = root / "worker-mount"
    executor.update({
        "workerStorage": {"mountPath": str(worker_mount), "maxBytes": quota},
        "workersRoot": str(worker_mount / "w"), "hostWorkersRoot": str(worker_mount / "w"),
        "controlRoot": str(root / "control" / "executor"), "socketPath": str(root / "executor.sock"),
        "usePublishedDaemonBindings": True,
    })
    drain = root / "control" / "drain"
    broker.update({"port": args.port, "workerRoot": executor["workersRoot"], "capacityDrainFile": str(drain)})
    broker["executor"].update({"socketPath": executor["socketPath"], "token": executor["apiToken"]})
    for service in compose["services"].values():
        service["labels"] = {**service.get("labels", {}), "runtime-os.standby": args.project}
        run("docker", "image", "inspect", service["image"], "--format", "{{.Id}}")
    recovery = compose["services"]["recovery"]
    if set(recovery["networks"]) != {"control"}:
        raise ValueError("Expected the recovery endpoint on the API control network")
    recovery["networks"]["control"]["aliases"] = [args.project + "-recovery"]

    document(saved, executor)
    document(root / "broker.json", broker)
    document(root / "compose.json", compose)
    document(root / "control" / "policy.json", {
        "project": args.project, "composeFile": str(root / "compose.json"),
        "demandFile": str(demand), "drainFile": str(drain),
        "healthUrl": f"http://{broker['host']}:{args.port}/health/live",
        "workerDaemon": daemon, "executorId": executor["instanceId"],
        "idleSeconds": 3600, "minMemoryBytes": 6 * 1024**3,
        "minFreeBytes": {"/opt": 8 * 1024**3, str(storage.parent): 10 * 1024**3},
    })
    write(root / "opencode-autoscale.py", Path(__file__).with_name("opencode-autoscale.py").read_text(), 0o755)
    mount_unit = run("systemd-escape", "--path", "--suffix=mount", str(worker_mount))
    manager = Path("/etc/systemd/system")
    write(manager / mount_unit, f"""[Unit]
Description=Bounded OpenCode standby workspace
RequiresMountsFor={storage.parent}

[Mount]
What={storage}
Where={worker_mount}
Type=ext4
Options=loop,nodev,nosuid
""", 0o644)
    write(manager / (args.project + ".service"), f"""[Unit]
Description=Temporal OpenCode standby
Requires=docker.service {mount_unit}
After=docker.service {mount_unit}
RequiresMountsFor={demand.parent}

[Service]
Type=simple
UMask=0077
ExecStart=/usr/bin/python3 {root}/opencode-autoscale.py {root}/control/policy.json
Restart=on-failure
RestartSec=5

[Install]
WantedBy=multi-user.target
""", 0o644)
    run("systemctl", "daemon-reload")
    run("systemctl", "enable", args.project + ".service")
    run("systemctl", "restart", args.project + ".service")
    print(f"Started {args.project}.service with its bounded workspace mount")
    if args.docker_run_manifest:
        manifest = args.docker_run_manifest.resolve(strict=True)
        old_manifest = read(manifest)
        updated = register_daemon_mount(read(manifest), worker_mount)
        if old_manifest != updated:
            document(manifest, updated)
            print("Recorded the standby workspace bind for the dedicated Docker daemon. Apply it after draining work.")
    if args.java_connection:
        path = args.java_connection.resolve(strict=True)
        updated = java_configuration(read(path), args)
        if read(path) != updated:
            backup = path.with_name(path.name + ".before-" + args.project)
            with backup.open("xb") as file:
                file.write(path.read_bytes())
            document(path, updated)
            print("Saved the Java node configuration. Restart the API after draining active work.")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for option in ("root", "primary", "storage", "demand"):
        parser.add_argument("--" + option, required=True, type=Path)
    parser.add_argument("--project", required=True)
    parser.add_argument("--port", required=True, type=int)
    parser.add_argument("--api-uid", type=int, default=10001)
    parser.add_argument("--java-connection", type=Path)
    parser.add_argument("--java-endpoint")
    parser.add_argument("--java-demand")
    parser.add_argument("--docker-run-manifest", type=Path)
    args = parser.parse_args()
    if os.geteuid() != 0 or not 1024 <= args.port <= 65535 or args.api_uid <= 0:
        parser.error("Root, a valid unprivileged port and Java's non-root UID are required")
    if any((args.java_connection, args.java_endpoint, args.java_demand)) and not (
        args.java_connection and args.java_endpoint and args.java_demand
        and re.fullmatch(r"http://[a-zA-Z0-9.-]+:" + str(args.port), args.java_endpoint)
        and re.fullmatch(r"/[a-zA-Z0-9_./-]+", args.java_demand)
        and Path(args.java_demand).name == args.demand.name
    ):
        parser.error("Provide the Java connection file, private HTTP endpoint and matching in-container demand file together")
    os.umask(0o077)
    configure(args)


if __name__ == "__main__":
    main()
