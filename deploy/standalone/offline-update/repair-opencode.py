#!/usr/bin/env python3
"""Repair OpenCode prerequisites on an installed, standard ROS21 offline site."""
import argparse
import datetime
import fcntl
import os
from pathlib import Path
import re
import shutil
import signal
import subprocess
import sys
import tempfile
from collections import namedtuple

from opencode_policy import grant_python
from update import (PACKAGE, Update, atomic_write, encode, interrupted, journal_file,
                    output, read_json, require, run, site_file, sync_dir, under)


GIB = 1024 ** 3
FSTAB = Path("/etc/fstab")
SERVICES = (
    ("executor-daemon",),
    ("executor1", "executor2", "studio-executor"),
    ("node1", "node2", "recovery1", "recovery2", "studio"),
    ("worker1", "worker2"),
)
SLOTS = (
    ("executor1", "node1", "recovery1"),
    ("executor2", "node2", "recovery2"),
)
Workspace = namedtuple("Workspace", "service path size")


def mount_for(path):
    return Path(output("findmnt", "-n", "-o", "TARGET", "-T", path))


def storage_policy(workers, existing, quota):
    mount = mount_for(workers)
    if mount == workers and workers.stat().st_dev != workers.parent.stat().st_dev:
        fs = os.statvfs(str(workers))
        limit = existing.get("maxBytes", quota)
        require(type(limit) is int and 0 < fs.f_frsize * fs.f_blocks <= limit,
                f"Existing dedicated filesystem exceeds configured quota: {workers}")
        require(existing.get("mountPath", str(workers)) == str(workers),
                f"Existing mountPath differs from the workspace mount: {workers}")
        return {"mountPath": str(workers), "maxBytes": limit}, False
    require(not existing, f"Configured Worker mount is absent or differs from its policy: {workers}")
    require(mount != workers, f"Shared-device bind mounts do not enforce a Worker disk limit: {workers}")
    nested = output("findmnt", "-Rrn", "-o", "TARGET", mount).splitlines()
    require(not any(workers in Path(entry).parents for entry in nested),
            f"Worker directory contains a nested mount: {workers}")
    return {"mountPath": str(workers), "maxBytes": quota}, True


def plan(site, quota):
    services = site.raw["services"]
    for group in SERVICES:
        require(set(group) <= services.keys(), "Expected the ROS21 standalone Compose topology.")
    replacements, workspaces, daemons = {}, [], set()
    main_daemon = output("docker", "info", "--format", "{{.ID}}")
    for executor, node, recovery in SLOTS:
        service = services[executor]
        env = service["environment"]
        require(env.get("CLINE_EXECUTOR_PUBLISHED_DAEMON_BINDINGS") == "1",
                f"{executor}: dynamic private daemon bindings are required.")
        path = site_file(service, env["CLINE_EXECUTOR_CONFIG"], site.root)
        config = read_json(path)
        require(config.get("maxWorkers") == 1 and config.get("workerRuntime") == "cline-python311",
                f"{executor}: expected one isolated Python Worker.")
        socket = Path(config["dockerSocket"])
        require(socket.resolve() == socket and under(socket, site.root) and socket.is_socket(),
                f"{executor}: private Docker socket unavailable.")
        host = ("--host", "unix://" + str(socket))
        daemon_id = output("docker", *host, "info", "--format", "{{.ID}}")
        require(daemon_id != main_daemon and daemon_id == config["expectedDaemonId"],
                f"{executor}: wrong private Docker daemon.")
        daemons.add(host)
        workers = Path(config["workersRoot"])
        require(workers.is_dir() and workers.resolve() == workers and workers != site.root
                and under(workers, site.root) and str(workers) == config.get("hostWorkersRoot")
                and re.fullmatch(r"/[\w./-]+", str(workers), re.ASCII),
                f"{executor}: invalid workspace directory.")
        storage, provision = storage_policy(workers, config.get("workerStorage") or {}, quota)
        if provision:
            used = int(output("du", "-sxB1", workers).split()[0])
            require(used < quota * 0.90, f"{executor}: raise --size-gib to fit the existing workspace.")
            workspaces.append(Workspace(executor, workers, quota))
        else:
            result = subprocess.run(["findmnt", "--fstab", "-n", "-o", "TARGET", "-M", str(workers)],
                                    stdout=subprocess.PIPE, text=True, timeout=10)
            require(result.returncode == 0 and result.stdout.splitlines() == [str(workers)],
                    f"{executor}: expected one persistent fstab entry for the existing Worker mount.")
        replacements[path] = (config, dict(grant_python(config), workerStorage=storage))
        for role in (node, recovery):
            service = services[role]
            path = site_file(service, service["environment"]["CLINE_GOVERNANCE_CONFIG"], site.root)
            config = read_json(path)
            replacements[path] = (config, grant_python(config))
    require(len(daemons) == 1, "Expected one dedicated daemon shared by the ROS21 analysis slots.")
    require(len({entry.path for entry in workspaces}) == len(workspaces), "Worker directories must be unique.")
    changes = {path: encode(new) for path, (old, new) in replacements.items() if old != new}
    return changes, workspaces, daemons


def mount_entries(fstab, workspaces, backup):
    lines = fstab.decode().splitlines()
    records = [line.split() for line in lines if line.strip() and not line.lstrip().startswith("#")]
    for entry in workspaces:
        require(not any(len(row) > 1 and row[1] == str(entry.path) for row in records),
                f"An fstab entry already exists for {entry.path}; resolve it before repair.")
        disk = backup / (entry.service + ".ext4")
        lines.append(f"{disk} {entry.path} ext4 loop,nodev,nosuid 0 0")
    return ("\n".join(lines) + "\n").encode()


def stage_disks(workspaces, backup):
    require(shutil.disk_usage(backup).free >= sum(item.size for item in workspaces) + 2 * GIB,
            "Insufficient free space for the dedicated Worker filesystems.")
    for entry in workspaces:
        disk = backup / (entry.service + ".ext4")
        with disk.open("xb"):
            pass
        run("fallocate", "-l", entry.size, disk)
        run("mkfs.ext4", "-q", "-F", disk)


def services_command(site, action, names):
    if not names:
        return
    if action == "stop":
        run(*site.command("stop", "-t", "40", *names), timeout=360)
    else:
        run(*site.command("up", "-d", "--no-deps", "--no-build", "--pull", "never",
                          "--force-recreate", "--wait", "--wait-timeout", "240", *names), timeout=360)


def resume(site, groups):
    for names in groups:
        services_command(site, "up", names)


def apply(site, changes, workspaces, daemons):
    site.ensure_idle(daemons)
    groups = [tuple(name for name in group if output(*site.command("ps", "--status", "running", "-q", name)))
              for group in SERVICES]
    require("executor-daemon" in groups[0], "Start the existing private daemon before running repair.")
    require(not workspaces or all(shutil.which(name) for name in ("fallocate", "mkfs.ext4", "mount", "umount")),
            "Repair requires fallocate, mkfs.ext4, mount and umount.")
    original = {path: path.read_bytes() for path in changes}
    fstab = FSTAB.read_bytes() if workspaces else None
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S-")
    backup = Path(tempfile.mkdtemp(prefix="opencode-" + stamp, dir=str(site.work)))
    old_dirs = {entry.path: entry.path.with_name(entry.path.name + ".before-" + backup.name)
                for entry in workspaces}
    new_fstab = mount_entries(fstab, workspaces, backup) if workspaces else None
    if workspaces:
        journal_file(backup / "fstab.before", fstab)
        stage_disks(workspaces, backup)
    for index, data in enumerate(original.values()):
        journal_file(backup / ("config-" + str(index)), data)
    journal_file(backup / "state.json", encode({"root": str(site.root), "running": groups,
                 "configs": list(map(str, original)), "oldWorkspaces": {
                     str(path): str(old) for path, old in old_dirs.items()}}))
    sync_dir(backup)
    print(f"Repair backups: {backup}", flush=True)
    moved, mounted, written, stopped = [], [], [], []
    fstab_written = False
    restarting = False
    try:
        # Stop the Temporal pollers first so they cannot claim new analysis while files are moved.
        stopped.append(groups[-1])
        services_command(site, "stop", groups[-1])
        site.ensure_idle(daemons)
        require(all(path.read_bytes() == data for path, data in original.items()),
                "Native configuration changed while preparing repair.")
        require(fstab is None or FSTAB.read_bytes() == fstab, "fstab changed while preparing repair.")
        for group in reversed(groups[:-1]):
            stopped.append(group)
            services_command(site, "stop", group)
        for entry in workspaces:
            source = entry.path
            previous = old_dirs[source]
            require(not previous.exists() and not previous.is_symlink(), "Workspace backup path already exists.")
            source.rename(previous)
            moved.append(source)
            source.mkdir()
            run("mount", "-o", "loop,nodev,nosuid", backup / (entry.service + ".ext4"), source)
            mounted.append(source)
            run("cp", "-ax", str(previous) + "/.", source, timeout=1800)
            storage_policy(source, {}, entry.size)
            run("sync", "-f", source)
        if workspaces:
            fstab_written = True
            atomic_write(FSTAB, new_fstab)
            run("systemctl", "daemon-reload")
        for path, data in changes.items():
            written.append(path)
            atomic_write(path, data)
        restarting = True
        resume(site, groups[:-1])
        daemon_container = site.container("executor-daemon")
        for entry in workspaces:
            expected_device = str(entry.path.stat().st_dev)
            require(output("docker", "exec", daemon_container, "stat", "-c", "%d", entry.path)
                    == expected_device, f"Dedicated daemon cannot see Worker mount: {entry.path}")
        journal_file(backup / "storage-and-policy-ready", b"")
    except (Exception, KeyboardInterrupt):
        try:
            if restarting:
                for group in reversed(groups):
                    services_command(site, "stop", group)
            for path in reversed(written):
                atomic_write(path, original[path])
            if fstab_written:
                atomic_write(FSTAB, fstab)
                run("systemctl", "daemon-reload")
            for source in reversed(mounted):
                run("umount", source)
            for source in reversed(moved):
                if source.exists():
                    source.rmdir()
                old_dirs[source].rename(source)
            resume(site, list(reversed(stopped)))
            journal_file(backup / "rolled-back", b"")
        except (Exception, KeyboardInterrupt) as rollback:
            raise RuntimeError(f"Automatic rollback incomplete. Backups: {backup}. {rollback}") from rollback
        raise
    # Once pollers are enabled, new tasks may write to the migrated workspace.
    # Preserve that workspace even if launching a poller returns an error.
    try:
        services_command(site, "up", groups[-1])
    except (Exception, KeyboardInterrupt) as error:
        raise RuntimeError(f"Storage and policy migrated. Check and start the original Temporal "
                           f"pollers ({', '.join(groups[-1])}). Backups: {backup}. {error}") from error
    journal_file(backup / "complete", b"")
    print("OpenCode prerequisites repaired. Verify a new attachment analysis in Web.", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("/opt/ros21"))
    parser.add_argument("--postgres-container")
    parser.add_argument("--size-gib", type=int, default=8)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    require(sys.platform == "linux" and os.geteuid() == 0, "Run as root on the Linux Runtime OS Docker host.")
    require(1 <= args.size_gib <= 256, "--size-gib must be between 1 and 256.")
    os.umask(0o077)
    signal.signal(signal.SIGTERM, interrupted)
    if subprocess.run(["docker", "compose", "version"], stdout=subprocess.DEVNULL,
                      stderr=subprocess.DEVNULL).returncode:
        compose = PACKAGE / "bin/docker-compose"
        require(compose.is_file(), "Docker Compose or the bundled Compose binary is required.")
        compose.chmod(compose.stat().st_mode | 0o100)
        os.environ["RUNTIME_OS_COMPOSE_BIN"] = str(compose)
    site = Update(args.root, read_json(PACKAGE / "manifest.json"), args.postgres_container)
    run(*site.command("config", "--quiet"))
    if args.check:
        changes, workspaces, _ = plan(site, args.size_gib * GIB)
        print(f"Plan: {len(changes)} Native configuration files, {len(workspaces)} dedicated workspaces.")
        return
    site.work.mkdir(mode=0o700, exist_ok=True)
    require(site.work.resolve() == site.work, "Unsafe backup directory.")
    with (site.work / ".lock").open("a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        changes, workspaces, daemons = plan(site, args.size_gib * GIB)
        if not changes and not workspaces:
            print("OpenCode prerequisites already configured. No services restarted.")
            return
        apply(site, changes, workspaces, daemons)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, subprocess.SubprocessError, ValueError, KeyError, KeyboardInterrupt) as error:
        print(f"OpenCode repair stopped: {error}", file=sys.stderr)
        sys.exit(1)
