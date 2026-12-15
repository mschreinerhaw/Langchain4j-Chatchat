#!/usr/bin/env python3
"""Repair OpenCode prerequisites on an installed, standard ROS21 offline site."""
import argparse
import datetime
import fcntl
import os
from pathlib import Path
import re
import signal
import subprocess
import sys
import tempfile

from opencode_policy import grant_python
from update import (PACKAGE, Update, atomic_write, encode, interrupted, journal_file,
                    output, read_json, require, run, site_file, sync_dir, under)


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


def plan(site):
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
        require(type(config.get("maxWorkers")) is int and config["maxWorkers"] > 0 and config.get("workerRuntime") == "cline-python311",
                f"{executor}: expected positive Python Worker capacity.")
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
        workspaces.append(workers)
        updated = dict(grant_python(config))
        updated.pop("workerStorage", None)
        replacements[path] = (config, updated)
        for role in (node, recovery):
            service = services[role]
            path = site_file(service, service["environment"]["CLINE_GOVERNANCE_CONFIG"], site.root)
            config = read_json(path)
            replacements[path] = (config, grant_python(config))
    require(len(daemons) == 1, "Expected one dedicated daemon shared by the ROS21 analysis slots.")
    require(len(set(workspaces)) == len(workspaces), "Worker directories must be unique.")
    changes = {path: encode(new) for path, (old, new) in replacements.items() if old != new}
    return changes, workspaces, daemons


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
    original = {path: path.read_bytes() for path in changes}
    stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S-")
    backup = Path(tempfile.mkdtemp(prefix="opencode-" + stamp, dir=str(site.work)))
    for index, data in enumerate(original.values()):
        journal_file(backup / ("config-" + str(index)), data)
    journal_file(backup / "state.json", encode({"root": str(site.root), "running": groups,
                 "configs": list(map(str, original)), "workspaces": list(map(str, workspaces))}))
    sync_dir(backup)
    print(f"Repair backups: {backup}", flush=True)
    written, stopped = [], []
    restarting = False
    try:
        # Stop the Temporal pollers first so they cannot claim new analysis during repair.
        stopped.append(groups[-1])
        services_command(site, "stop", groups[-1])
        site.ensure_idle(daemons)
        require(all(path.read_bytes() == data for path, data in original.items()),
                "Native configuration changed while preparing repair.")
        for group in reversed(groups[:-1]):
            stopped.append(group)
            services_command(site, "stop", group)
        for path, data in changes.items():
            written.append(path)
            atomic_write(path, data)
        restarting = True
        resume(site, groups[:-1])
        daemon_container = site.container("executor-daemon")
        for directory in workspaces:
            info = directory.stat()
            expected = f"{info.st_dev}:{info.st_ino}"
            require(output("docker", "exec", daemon_container, "stat", "-c", "%d:%i", directory)
                    == expected, f"Dedicated daemon cannot see Worker directory: {directory}")
        journal_file(backup / "storage-and-policy-ready", b"")
    except (Exception, KeyboardInterrupt):
        try:
            if restarting:
                for group in reversed(groups):
                    services_command(site, "stop", group)
            for path in reversed(written):
                atomic_write(path, original[path])
            resume(site, list(reversed(stopped)))
            journal_file(backup / "rolled-back", b"")
        except (Exception, KeyboardInterrupt) as rollback:
            raise RuntimeError(f"Automatic rollback incomplete. Backups: {backup}. {rollback}") from rollback
        raise
    try:
        services_command(site, "up", groups[-1])
    except (Exception, KeyboardInterrupt) as error:
        raise RuntimeError(f"Configuration updated. Check and start the original Temporal "
                           f"pollers ({', '.join(groups[-1])}). Backups: {backup}. {error}") from error
    journal_file(backup / "complete", b"")
    print("OpenCode prerequisites repaired. Verify a new attachment analysis in Web.", flush=True)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--root", type=Path, default=Path("/opt/ros21"))
    parser.add_argument("--postgres-container")
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    require(sys.platform == "linux" and os.geteuid() == 0, "Run as root on the Linux Runtime OS Docker host.")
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
        changes, workspaces, _ = plan(site)
        print(f"Plan: {len(changes)} Native configuration files, {len(workspaces)} system workspace roots.")
        return
    site.work.mkdir(mode=0o700, exist_ok=True)
    require(site.work.resolve() == site.work, "Unsafe backup directory.")
    with (site.work / ".lock").open("a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        changes, workspaces, daemons = plan(site)
        if not changes:
            print("OpenCode prerequisites already configured. No services restarted.")
            return
        apply(site, changes, workspaces, daemons)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, subprocess.SubprocessError, ValueError, KeyError, KeyboardInterrupt) as error:
        print(f"OpenCode repair stopped: {error}", file=sys.stderr)
        sys.exit(1)
