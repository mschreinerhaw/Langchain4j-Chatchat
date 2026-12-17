#!/usr/bin/env python3
"""Upgrade the standard existing Runtime OS standalone PostgreSQL installation."""
import argparse
import datetime
import fcntl
import hashlib
import json
import os
from pathlib import Path
import re
import shutil
import signal
import stat
import subprocess
import sys
import tempfile

from opencode_policy import grant_python
from roles import CORE, MIGRATIONS, NATIVE, SERVICES

PACKAGE = Path(__file__).resolve().parent
DATABASE_OWNERS = {
    "live_runtime_api": "chatchat_api",
    "live_runtime_mcp": "chatchat_mcp",
    "chatchat_news": "chatchat_news",
}
NATIVE_CONFIG = ("CLINE_EXECUTOR_CONFIG", "CLINE_GOVERNANCE_CONFIG", "CLINE_BUSINESS_CONFIG")
CHANGE_ORDER = (
    ("mcp", "news", "frontend-resource-hub", "frontend-worker"),
    ("api",),
    ("executor1", "executor2", "studio-executor"),
    ("node1", "node2", "recovery1", "recovery2", "studio"),
    ("worker1", "worker2"),
    ("gateway",),
)


def require(condition, message):
    if not condition:
        raise RuntimeError(message)


def run(*args, quiet=False, capture=False, **kwargs):
    return subprocess.run(
        [str(arg) for arg in args], check=True, timeout=kwargs.pop("timeout", 300),
        stdout=subprocess.PIPE if capture else subprocess.DEVNULL if quiet else kwargs.pop("stdout", None),
        stderr=subprocess.PIPE if quiet else None, **kwargs,
    )


def output(*args, **kwargs):
    return run(*args, capture=True, **kwargs).stdout.decode().strip()


def read_json(path):
    require(path.is_file() and not path.is_symlink(), f"Missing regular file: {path}")
    return json.loads(path.read_bytes())


def encode(payload):
    return (json.dumps(payload, indent=2, ensure_ascii=False) + "\n").encode()


def sha(path):
    with path.open("rb") as handle:
        checksum = hashlib.sha256()
        for block in iter(lambda: handle.read(4 * 1024 * 1024), b""):
            checksum.update(block)
    return checksum.hexdigest()


def under(path, root):
    try:
        path.relative_to(root)
    except ValueError:
        return False
    return True


def verify_payload():
    manifest = read_json(PACKAGE / "manifest.json")
    for name, digest in manifest["files"].items():
        path = PACKAGE / name
        require(under(path.resolve(), PACKAGE) and path.is_file() and not path.is_symlink(),
                f"Invalid package file: {name}")
        require(sha(path) == digest, f"SHA-256 mismatch: {name}")
    return manifest


def sync_dir(path):
    directory = os.open(path, os.O_DIRECTORY)
    try:
        os.fsync(directory)
    finally:
        os.close(directory)


def journal_file(path, data):
    with path.open("xb") as handle:
        handle.write(data)
        handle.flush()
        os.fsync(handle.fileno())


def atomic_write(path, data):
    previous = path.stat()
    fd, temporary = tempfile.mkstemp(prefix=".runtime-update-", dir=path.parent)
    try:
        with os.fdopen(fd, "wb") as handle:
            os.fchmod(handle.fileno(), stat.S_IMODE(previous.st_mode))
            os.fchown(handle.fileno(), previous.st_uid, previous.st_gid)
            handle.write(data)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temporary, path)
        sync_dir(path.parent)
    finally:
        if os.path.isfile(temporary):
            os.unlink(temporary)


def docker_image(ref, host=()):
    image = json.loads(output("docker", *host, "image", "inspect", ref))[0]
    require((image["Os"], image["Architecture"]) == ("linux", "amd64"), f"Invalid platform: {ref}")
    return image["Id"]


def verify_image(item, host=()):
    identity = docker_image(item["reference"], host)
    require(identity in item["identities"], f"Unexpected image identity: {item['reference']}")
    return identity


def site_file(service, container_path, root):
    matches = []
    target = Path(container_path)
    require(target.is_absolute(), "Native configuration needs an absolute path")
    for mount in service.get("volumes", []):
        if not isinstance(mount, dict) or mount.get("type") != "bind":
            continue
        destination = Path(mount["target"])
        if under(target, destination):
            matches.append((len(destination.parts), Path(mount["source"]) / target.relative_to(destination)))
    require(matches, f"No existing bind mount for {container_path}")
    path = max(matches)[1]
    path = path if path.is_absolute() else root / path
    require(path.resolve() == path and under(path, root) and path.is_file(),
            f"Configuration must be a regular file under {root}: {path}")
    return path


class Update:
    def __init__(self, root, manifest, postgres):
        self.root = root.resolve(strict=True)
        self.file = self.root / "compose.json"
        self.site = read_json(self.root / "installation.json")
        self.raw = read_json(self.file)
        self.project = self.site["project"]
        require(re.fullmatch(r"[a-z0-9][a-z0-9_-]*", self.project), "Invalid Compose project")
        bundled_compose = os.environ.get("RUNTIME_OS_COMPOSE_BIN")
        compose = (bundled_compose,) if bundled_compose else ("docker", "compose")
        self.prefix = (*compose, "--project-directory", self.root, "-p", self.project)
        self.manifest = manifest
        self.targets = {name: manifest["images"][role] for name, role in SERVICES.items()}
        self.db_container = postgres or self.container("postgresql")
        require(re.fullmatch(r"[A-Za-z0-9_.-]+", self.db_container), "Invalid PostgreSQL container name")
        self.work = self.root / ".runtime-updates"

    def command(self, *args, compose_file=None):
        return (*self.prefix, "-f", compose_file or self.file, *args)

    def container(self, name):
        ids = output(*self.command("ps", "--status", "running", "-q", name)).splitlines()
        require(len(ids) == 1, f"Exactly one running {name} container is required")
        return ids[0]

    def db(self, name, *args, as_owner=False):
        role = ("-e", "PGOPTIONS=-c role=" + DATABASE_OWNERS[name]) if as_owner else ()
        return ("docker", "exec", "-i", *role, self.db_container, *args, "-U", "postgres", "-d", name)

    def native(self):
        executors, configs = {}, {}
        for name in sorted(NATIVE - {"worker1", "worker2"}):
            svc = self.raw["services"][name]
            env = svc["environment"]
            keys = [key for key in NATIVE_CONFIG if env.get(key)]
            require(len(keys) == 1, f"Unrecognized Native configuration: {name}")
            key = keys[0]
            path = site_file(svc, env[key], self.root)
            settings = read_json(path)
            require(re.fullmatch(r"sha256:[0-9a-f]{64}", settings.get("workerImage", "")),
                    f"Missing pinned Worker image: {name}")
            configs[path] = settings
            if key == "CLINE_EXECUTOR_CONFIG":
                socket = Path(settings["dockerSocket"])
                require(socket.is_absolute() and socket.resolve() == socket and under(socket, self.root)
                        and socket.is_socket(), f"Missing isolated daemon socket: {name}")
                daemon = ("--host", "unix://" + str(socket))
                identity = output("docker", *daemon, "info", "--format", "{{.ID}}")
                require(identity == settings["expectedDaemonId"] and identity != self.host_id,
                        f"Private daemon binding mismatch: {name}")
                executors[path] = daemon
        return executors, configs

    def ensure_idle(self, daemons):
        for host in sorted(set(daemons)):
            require(not output("docker", *host, "ps", "-q"), "Wait for all active Native Workers to finish")
        sql = (
            "SELECT count(*) FROM public.agent_task_latest WHERE upper(trim(status)) NOT IN "
            "('SUCCEEDED','SUCCESS','COMPLETED','PARTIAL','PARTIAL_SUCCESS','EMPTY','NO_PRESENTABLE_RESULT',"
            "'INPUT_REQUIRED','COMPLETED_WITH_PARTIAL_EVIDENCE','FAILED','TIME_BUDGET_EXHAUSTED',"
            "'MODEL_BUDGET_EXHAUSTED','DLQ','CANCELLED','TIMEOUT_CANCELLED','KILLED','REJECTED')"
        )
        active = output(*self.db("live_runtime_api", "psql", "-XAt", "-v", "ON_ERROR_STOP=1"), "-c", sql)
        require(active == "0", f"Task ledger lists {active} non-terminal tasks")

    def python_images(self):
        # Probe as the MCP process, never via the host daemon or the Worker socket.
        try:
            rows = output(*self.db("live_runtime_mcp", "psql", "-XAt", "-v", "ON_ERROR_STOP=1", as_owner=True),
                          "-c", "SELECT DISTINCT docker_image FROM public.mcp_python_environment "
                                "WHERE status='PUBLISHED' ORDER BY docker_image", quiet=True, timeout=15)
            cid = self.container("mcp")
        except (subprocess.SubprocessError, RuntimeError):
            print("WARNING: cannot read MCP Python catalog. Check MCP and database availability.", flush=True)
            return
        for image in rows.splitlines():
            if not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9._/:@-]{1,298}", image):
                print("WARNING: invalid Python image reference", flush=True)
                continue
            try:
                digest = output("docker", "exec", cid, "sh", "-c",
                                'exec "${CHATCHAT_MCP_PYTHON_DOCKER_COMMAND:-docker}" image inspect --format "{{.Id}}" "$1"',
                                "sh", image, quiet=True, timeout=15)
                ok = bool(re.fullmatch(r"sha256:[a-f0-9]{64}", digest))
            except subprocess.SubprocessError:
                ok = False
            print(("MCP Python image verified: " if ok else "WARNING: MCP cannot resolve Python image: ") + image, flush=True)

    def plan(self):
        services = self.raw.get("services", {})
        require(set(self.targets) <= services.keys(), "Expected standard standalone /opt/ros21 service layout")
        require(all(isinstance(services[name].get("image"), str) and "build" not in services[name]
                    for name in self.targets), "Expected pinned image-based Compose services")
        run(*self.command("config", "--quiet"))
        self.host_id = output("docker", "info", "--format", "{{.ID}}")
        executors, configs = self.native()
        for path in executors:
            if "studio" in path.name:
                continue
            workers = Path(configs[path]["workersRoot"])
            capacity = configs[path].get("maxWorkers")
            require(workers.is_absolute() and workers.is_dir() and workers.resolve() == workers
                    and str(workers) == configs[path].get("hostWorkersRoot")
                    and type(capacity) is int and capacity > 0,
                    f"Invalid Worker directory or capacity for {path}")
        self.ensure_idle(executors.values())
        for name, owner in DATABASE_OWNERS.items():
            require(output(*self.db(name, "psql", "-XAt", "-v", "ON_ERROR_STOP=1", as_owner=True),
                           "-c", "SELECT current_user") == owner, f"Database owner role unavailable: {name}")
        self.python_images()
        previous = {}
        for name, image in self.targets.items():
            cid = self.container(name)
            previous[name] = output("docker", "inspect", "--format", "{{.Image}}", cid)
            require(docker_image(services[name]["image"]) == previous[name],
                    f"Running image differs from Compose: {name}")
            print(f"{name} {previous[name][:19]} -> {image['reference']}", flush=True)
        root = Path(output("docker", "info", "--format", "{{.DockerRootDir}}"))
        estimated = sum(image["bytes"] for image in self.manifest["images"].values()
                        if not self.local_image_matches(image))
        require(shutil.disk_usage(root).free > estimated + 2 * 1024 ** 3,
                "Insufficient root Docker storage for offline image import")
        return previous, executors, configs

    def via_compose(self, action, names):
        if not names:
            return
        args = ("-t", "40") if action == "stop" else (
            "-d", "--no-deps", "--no-build", "--pull", "never", "--force-recreate", "--wait", "--wait-timeout", "240",
        )
        run(*self.command(action, *args, *names), timeout=360)

    def stop(self):
        for names in reversed(CHANGE_ORDER):
            self.via_compose("stop", names)

    def check_api_network(self, name):
        if self.raw["services"][name].get("network_mode") != "service:api":
            return
        api = output("docker", "inspect", "--format", "{{.Id}}", self.container("api"))
        actual = output("docker", "inspect", "--format", "{{.HostConfig.NetworkMode}}", self.container(name))
        require(actual == "container:" + api, f"{name} is not attached to the current API network")

    def start(self, expected):
        for names in CHANGE_ORDER:
            self.via_compose("up", names)
            for name in names:
                identity = output("docker", "inspect", "--format", "{{.Image}}", self.container(name))
                require(identity == expected[name], f"Wrong running image: {name}")
                self.check_api_network(name)

    def local_image_matches(self, item):
        result = subprocess.run(
            ["docker", "image", "inspect", "--format", "{{.Id}}", item["reference"]],
            stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, check=False, timeout=10, text=True,
        )
        if result.returncode:
            return False
        require(result.stdout.strip() in item["identities"], f"Image tag collision: {item['reference']}")
        return True

    def import_payload(self):
        for name in self.manifest["archives"]:
            run("docker", "image", "load", "-i", PACKAGE / name, timeout=1800)
        for item in self.manifest["images"].values():
            verify_image(item)

    def import_workers(self, daemons):
        identities = {}
        for host in sorted(set(daemons)):
            for role in ("native", "opencode"):
                item = self.manifest["images"][role]
                with subprocess.Popen(["docker", "image", "save", item["reference"]], stdout=subprocess.PIPE) as save:
                    try:
                        run("docker", *host, "image", "load", stdin=save.stdout, timeout=1800)
                    finally:
                        save.stdout.close()
                    require(save.wait() == 0, "Offline Worker export failed")
                identities[host, role] = verify_image(item, host)
        return identities

    def changes(self, executors, configs, IDs):
        candidate = json.loads(encode(self.raw))
        for name, image in self.targets.items():
            candidate["services"][name].update(image=image["reference"], pull_policy="never")
        services = candidate["services"]
        worker = services["frontend-worker"]
        worker["tmpfs"] = [entry if entry.split(":", 1)[0] != "/app/jobs"
                           else re.sub(r"(?<=\b)(uid|gid)=1001\b", r"\1=10001", entry)
                           for entry in worker.get("tmpfs", [])]
        hub_env = services["frontend-resource-hub"].get("environment", {})
        hub_env.setdefault("WORKER_URL", "http://frontend-worker:8081")
        for name in ("api", "worker1", "worker2"):
            env = services[name]["environment"]
            if executors and env.get("CHATCHAT_RUNTIME_CODING_UNIFIED_ENABLED", "").lower() == "true":
                properties = json.loads(env.get("SPRING_APPLICATION_JSON") or "{}")
                env.setdefault("CHATCHAT_CODING_WORKSPACE_ENABLED", "true")
                env.setdefault("CHATCHAT_CODING_WORKSPACE_SQLGLOT_PYTHON", "/usr/bin/python3")
                properties["chatchat.runtime.coding.unified.open-code-enabled"] = True
                env["SPRING_APPLICATION_JSON"] = json.dumps(properties, separators=(",", ":"))
            if hub_env.get("HUB_TOKEN"):
                env.setdefault("CHATCHAT_REPORT_EXPORT_RENDERER_URL",
                               "http://frontend-resource-hub:8080/api/v1/report-pdf")
                env.setdefault("CHATCHAT_REPORT_EXPORT_RENDERER_TOKEN", hub_env["HUB_TOKEN"])
        result = {self.file: encode(candidate)}
        for mount in services["gateway"].get("volumes", []):
            if isinstance(mount, dict) and mount.get("target") == "/srv/coding-monitor":
                monitor = services["gateway"]
                for filename in ("app.js", "index.html", "style.css"):
                    path = site_file(monitor, "/srv/coding-monitor/" + filename, self.root)
                    result[path] = (PACKAGE / "coding-monitor" / filename).read_bytes()
        native_ids = {IDs[host, "native"] for host in executors.values()}
        require(len(native_ids) == 1, "All private daemons must agree on the Native image ID")
        for path, config in configs.items():
            config = dict(config, workerImage=next(iter(native_ids)))
            open_code_executor = path in executors and "studio" not in path.name
            open_code_gateway = "executor" in config and "issuerKeys" in config
            if open_code_executor:
                config["openCodeWorkerImage"] = IDs[executors[path], "opencode"]
            if open_code_gateway:
                config["enableOpenCode"] = True
            if open_code_executor or open_code_gateway:
                config = grant_python(config)
            result[path] = encode(config)
        return result

    def backup(self, previous, changes):
        stamp = datetime.datetime.now(datetime.timezone.utc).strftime("%Y%m%dT%H%M%S%fZ")
        backup = self.work / stamp
        backup.mkdir(mode=0o700)
        files = []
        for index, (path, content) in enumerate(changes.items()):
            journal_file(backup / f"old-{index}", path.read_bytes())
            journal_file(backup / f"new-{index}", content)
            files.append(str(path.relative_to(self.root)))
        journal_file(backup / "state.json",
                     encode({"project": self.project, "previous": previous, "files": files}))
        run(*self.command("config", "--quiet", compose_file=backup / "new-0"))
        for name in MIGRATIONS:
            dump = backup / (name + ".dump")
            with dump.open("xb") as handle:
                run(*self.db(name, "pg_dump", "-Fc"), stdout=handle, timeout=1800)
                handle.flush()
                os.fsync(handle.fileno())
            with dump.open("rb") as handle:
                run("docker", "exec", "-i", self.db_container, "pg_restore", "--list", stdin=handle, quiet=True)
        sync_dir(backup)
        sync_dir(self.work)
        return backup

    def rollback(self, backup, automatic=False):
        require(backup.resolve().parent == self.work.resolve() and (backup / "transition").is_file(),
                "Backup does not belong to the active installation")
        state = read_json(backup / "state.json")
        require(state["project"] == self.project and set(state["previous"]) == set(self.targets),
                "Backup topology mismatch")
        if not automatic:
            self.host_id = output("docker", "info", "--format", "{{.ID}}")
            executors, _ = self.native()
            self.ensure_idle(executors.values())
        files = {}
        for index, location in enumerate(state["files"]):
            path = self.root / location
            require(path.resolve() == path and under(path, self.root) and path.is_file(),
                    f"Invalid backup target: {path}")
            old, new = ((backup / f"{side}-{index}").read_bytes() for side in ("old", "new"))
            require(path.read_bytes() in (old, new), f"Configuration changed after update: {path}")
            files[path] = old
        before = read_json(backup / "old-0")
        for name, identity in state["previous"].items():
            require(docker_image(before["services"][name]["image"]) == identity,
                    f"Old image tag missing or changed: {name}")
        self.stop()
        for path, data in files.items():
            atomic_write(path, data)
        self.start(state["previous"])
        (backup / "rolled-back").touch()
        print(f"Rollback complete: {backup}", flush=True)

    def apply(self):
        previous, executors, configs = self.plan()
        original = {path: path.read_bytes() for path in [self.file, *configs]}
        self.import_payload()
        ids = self.import_workers(executors.values())
        expected = {name: verify_image(image) for name, image in self.targets.items()}
        changes = self.changes(executors, configs, ids)
        if previous == expected and all(path.read_bytes() == data for path, data in changes.items()):
            print("Release already active", flush=True)
            return
        backup = self.backup(previous, changes)
        print(f"Local backups and rollback journal: {backup}", flush=True)
        self.ensure_idle(executors.values())
        require(all(path.read_bytes() == data for path, data in original.items()),
                "Site configuration changed during preflight")
        admission = ("gateway", "api", "worker1", "worker2")
        journal_file(backup / "transition", b"")
        sync_dir(backup)
        try:
            self.via_compose("stop", admission)
            self.ensure_idle(executors.values())
        except (Exception, KeyboardInterrupt):
            run(*self.command("start", *reversed(admission)))
            (backup / "rolled-back").touch()
            raise
        try:
            self.stop()
            for name, migrations in MIGRATIONS.items():
                for migration in migrations:
                    with (PACKAGE / "sql" / migration).open("rb") as sql:
                        run(*self.db(name, "psql", "-X", "-v", "ON_ERROR_STOP=1", as_owner=True),
                            stdin=sql, timeout=120)
            for path, data in changes.items():
                atomic_write(path, data)
            self.start(expected)
            self.python_images()
        except (Exception, KeyboardInterrupt):
            self.rollback(backup, automatic=True)
            raise
        (backup / "applied").touch()
        print("Offline update complete", flush=True)


def interrupted(signum, frame):
    raise KeyboardInterrupt("Update interrupted")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("verify", "check", "apply", "rollback"))
    parser.add_argument("--root", type=Path, default=Path("/opt/ros21"))
    parser.add_argument("--postgres-container")
    parser.add_argument("--backup", type=Path)
    args = parser.parse_args()
    os.umask(0o077)
    manifest = verify_payload()
    if args.action == "verify":
        print(f"Package verified: {manifest['revision']}")
        return
    require(sys.platform == "linux" and os.geteuid() == 0, "Run on the Linux Docker host using sudo")
    upgrade = Update(args.root, manifest, args.postgres_container)
    if args.action == "check":
        upgrade.plan()
        return
    if args.action == "rollback":
        require(args.backup is not None, "Rollback requires the reported --backup directory")
    signal.signal(signal.SIGTERM, interrupted)
    upgrade.work.mkdir(mode=0o700, exist_ok=True)
    require(upgrade.work.resolve() == upgrade.work, "Unsafe backup directory")
    with (upgrade.work / ".lock").open("a+") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        if args.action == "apply":
            upgrade.apply()
        else:
            upgrade.rollback(args.backup)


if __name__ == "__main__":
    try:
        main()
    except (RuntimeError, OSError, subprocess.SubprocessError, ValueError, KeyError, KeyboardInterrupt) as error:
        print(f"Runtime OS update stopped: {error}", file=sys.stderr)
        sys.exit(1)
