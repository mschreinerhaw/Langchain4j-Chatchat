"""Read-only Temporal diagnostics for the standard ROS21 Compose topology."""
import datetime
import json
import os
import subprocess
import sys
from pathlib import Path


def docker(*args):
    return subprocess.check_output(["docker", *args], timeout=18, stderr=subprocess.PIPE).decode()


PROBE = """
import socket, sys
try:
    ips = sorted({x[4][0] for x in socket.getaddrinfo("temporal", 7233, type=socket.SOCK_STREAM)})
except socket.gaierror as exc:
    print("DNS_FAILED", exc.errno)
    sys.exit()
try:
    with socket.create_connection(("temporal", 7233), timeout=4) as conn:
        print("TCP_OK", conn.getpeername()[0], *ips)
except OSError as exc:
    print("TCP_FAILED", type(exc).__name__, *ips)
"""


def probe(cid, expected):
    result = docker("exec", cid, "/usr/bin/python3", "-I", "-c", PROBE).split()
    print("temporal:7233", *result)
    if not result or result[0] != "TCP_OK":
        return False
    if not set(result[1:]).issubset(expected):
        print("DNS_TARGET_MISMATCH")
        return False
    return True


def queue(cid, namespace, name):
    cli = ("exec", cid, "temporal")
    address = ("--address", "127.0.0.1:7233")
    health = docker(*cli, "operator", "cluster", "health", *address).strip()
    print("Temporal", health)
    result = json.loads(docker(*cli, "task-queue", "describe", *address,
                               "--namespace", namespace, "--task-queue", name, "-o", "json"))
    now = datetime.datetime.now(datetime.timezone.utc)
    recent = set()
    for item in result.get("pollers") or []:
        stamp = item["lastAccessTime"].split(".")[0].rstrip("Z")
        age = int((now - datetime.datetime.strptime(stamp, "%Y-%m-%dT%H:%M:%S")
                   .replace(tzinfo=datetime.timezone.utc)).total_seconds())
        kind = item["taskQueueType"].lower()
        print(kind, "last poll seconds ago", age)
        if -5 <= age <= 120:
            recent.add(kind)
    for item in result.get("stats") or []:
        print(item["taskQueueType"], "approximate backlog", item.get("approximateBacklogCount"))
    if not {"workflow", "activity"} <= recent:
        print("POLLING_UNCONFIRMED: recheck after startup; workers may also be busy")
        return False
    return health == "SERVING"


def check_namespaces(rows, peers):
    # An API restart can replace its network namespace without changing the ID.
    api = rows.get("api")
    if not api:
        return False
    def namespace(row):
        pid = int(row["State"]["Pid"])
        if pid <= 0:
            raise ValueError("missing PID")
        return os.readlink("/proc/{}/ns/net".format(pid))
    expected = namespace(api)
    print("api", expected)
    ok = True
    for role in peers:
        row = rows.get(role)
        if not row:
            ok = False
            continue
        actual = namespace(row)
        match = actual == expected and row["HostConfig"]["NetworkMode"] == "container:" + api["Id"]
        print(role, actual, "OK" if match else "API_NETWORK_MISMATCH")
        ok = ok and match
    current = json.loads(docker("inspect", "--type", "container", api["Id"]))[0]
    if current["State"]["StartedAt"] != api["State"]["StartedAt"] or namespace(current) != expected:
        print("API changed during check; repeat diagnostics")
        return False
    return ok


def main():
    root = Path("/opt/ros21")
    services = json.loads((root / "compose.json").read_bytes())["services"]
    project = json.loads((root / "installation.json").read_bytes())["project"]
    rows = {}
    ok = True
    peers = sorted({"worker1", "worker2"} | {k for k, v in services.items()
                                            if v.get("network_mode") == "service:api"})
    for role in ["temporal-db", "temporal", "api"] + peers:
        try:
            row = json.loads(docker("inspect", "--type", "container", services[role]["container_name"]))[0]
        except subprocess.CalledProcessError:
            print(role, "CONTAINER_MISSING_OR_INACCESSIBLE")
            ok = False
            continue
        labels = row["Config"]["Labels"]
        if labels.get("com.docker.compose.project") != project or labels.get("com.docker.compose.service") != role:
            print(role, "PROJECT_OR_SERVICE_MISMATCH")
            ok = False
            continue
        state = row["State"]
        health = state.get("Health", {}).get("Status", "-")
        print(role, state["Status"], health, "exit", state["ExitCode"], "oom", state["OOMKilled"],
              "restarts", row["RestartCount"], flush=True)
        if state["Status"] != "running" or health not in ("healthy", "-"):
            ok = False
        if state["Status"] == "running":
            rows[role] = row
    ok = check_namespaces(rows, peers) and ok
    temporal = rows.get("temporal")
    if not temporal:
        print("TEMPORAL_NOT_RUNNING: check temporal-db and temporal logs")
        return False
    networks = temporal["NetworkSettings"]["Networks"]
    expected = {net.get(k) for net in networks.values() for k in ("IPAddress", "GlobalIPv6Address")}
    for role in ("api", "worker1", "worker2"):
        if role not in rows:
            continue
        row = rows[role]
        if role == "api":
            print("common networks", sorted(set(networks).intersection(row["NetworkSettings"]["Networks"])))
        print(role, flush=True)
        try:
            ok = probe(row["Id"], expected) and ok
        except subprocess.SubprocessError:
            print("PROBE_UNAVAILABLE")
            ok = False
    env = services["worker1"]["environment"]
    props = json.loads(env["SPRING_APPLICATION_JSON"])
    prefix = "chatchat.runtime.coding.temporal."
    print("Checking cluster health and workflow/activity polls", flush=True)
    return queue(temporal["Id"], props[prefix+"namespace"], props[prefix+"task-queue"]) and ok


if __name__ == "__main__":
    try:
        sys.exit(0 if main() else 1)
    except (OSError, KeyError, ValueError, subprocess.SubprocessError) as exc:
        print("Diagnostics incomplete:", type(exc).__name__, file=sys.stderr)
        sys.exit(2)
