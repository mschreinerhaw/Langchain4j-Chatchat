#!/usr/bin/env python3
"""Run one deployment-owned OpenCode standby beside a Temporal analysis pool."""

import argparse
import json
import logging
import os
from pathlib import Path
import re
import shutil
import stat
import subprocess
import time
from urllib.request import ProxyHandler, build_opener

LOG = logging.getLogger("opencode-autoscale")
HTTP = build_opener(ProxyHandler({}))


class Standby:
    def __init__(self, policy):
        self.policy = policy
        self.signal = Path(policy["demandFile"])
        self.drain = Path(policy["drainFile"])
        self.state = self.drain.with_name("idle.json")
        script = policy.get("runScript")
        self.script = Path(script) if script else None
        if self.script:
            name = policy["brokerName"]
            if not self.script.is_absolute() or not re.fullmatch(r"[A-Za-z0-9][A-Za-z0-9_.-]*", name):
                raise ValueError("Absolute standby script and a safe broker container name are required")
        else:
            self.compose = ["docker", "compose", "--file", policy["composeFile"], "--project-name", policy["project"]]
        self.services = ("executor", "broker", "recovery")
        self.idle_seconds = int(policy.get("idleSeconds", 3600))
        if self.idle_seconds < 3600:
            raise ValueError("The standby idle limit must be at least one hour")

    def command(self, *args, timeout=45):
        return subprocess.check_output(args, text=True, timeout=timeout).strip()

    def broker_id(self):
        if self.script:
            name = re.escape(self.policy["brokerName"])
            return self.command("docker", "ps", "--filter", f"name=^/{name}$", "--no-trunc", "-q")
        return self.command(*self.compose, "ps", "--status", "running", "-q", "broker")

    def capacity(self):
        with HTTP.open(self.policy["healthUrl"], timeout=7) as response:
            data = json.load(response)["capacity"]
        if (type(data["activeWorkers"]) is not int or type(data["settling"]) is not int
                or type(data["draining"]) is not bool):
            raise ValueError("Standby capacity receipt is incomplete")
        return data

    def active_allocations(self):
        for label in ("cline.executor", "runtime.oci-shell.executor"):
            active = self.command("docker", "--host", self.policy["workerDaemon"], "ps", "-a",
                                  "--filter", f"label={label}={self.policy['executorId']}",
                                  "--filter", "status=created", "--filter", "status=running",
                                  "--filter", "status=paused", "--filter", "status=restarting", "-q")
            if active:
                return active
        return ""

    def requested(self, now):
        st = self.signal.lstat()
        if not stat.S_ISREG(st.st_mode) or st.st_size != 0:
            raise ValueError("Invalid OpenCode demand marker")
        return 0 <= now - st.st_mtime <= 35

    def available(self):
        memory = next(int(line.split()[1])*1024 for line in Path("/proc/meminfo").read_text().splitlines()
                      if line.startswith("MemAvailable:"))
        return (memory >= self.policy["minMemoryBytes"] and
                all(shutil.disk_usage(path).free >= minimum for path, minimum in self.policy["minFreeBytes"].items()))

    def idle_since(self, broker, now):
        try:
            value = json.loads(self.state.read_text())
            if value["broker"] == broker and 0 <= now-value["since"]:
                return value["since"]
        except (FileNotFoundError, KeyError, ValueError, TypeError):
            pass
        temp = self.state.with_suffix(".tmp")
        temp.write_text(json.dumps({"broker": broker, "since": now}))
        temp.replace(self.state)
        return now

    def tick(self, now):
        wanted = self.requested(now)
        broker = self.broker_id()
        if not broker:
            self.state.unlink(missing_ok=True)
            if wanted and self.available():
                self.drain.unlink(missing_ok=True)
                if self.script:
                    self.command("bash", str(self.script), "start", timeout=120)
                else:
                    self.command(*self.compose, "up", "--detach", "--no-build", "--pull", "never", *self.services)
                LOG.info("started standby %s", self.policy["project"])
            return
        capacity = self.capacity()
        if wanted or capacity["activeWorkers"] or capacity["settling"] or self.active_allocations():
            self.state.unlink(missing_ok=True)
            self.drain.unlink(missing_ok=True)
            return
        if now-self.idle_since(broker, now) < self.idle_seconds:
            return
        self.drain.touch(exist_ok=True)
        try:
            # Admission and health share the broker's serialized reservation check.
            fence = self.capacity()
            if (not fence["draining"] or fence["activeWorkers"] or fence["settling"]
                    or self.active_allocations() or self.requested(time.time())):
                return
            if self.script:
                self.command("bash", str(self.script), "remove", timeout=90)
            else:
                self.command(*self.compose, "rm", "--stop", "--force", *self.services)
            self.state.unlink(missing_ok=True)
            LOG.info("destroyed idle standby %s", self.policy["project"])
        finally:
            self.drain.unlink(missing_ok=True)


def main():
    import fcntl

    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("policy", type=Path)
    args = parser.parse_args()
    logging.basicConfig(level=logging.INFO, format="%(asctime)s %(levelname)s %(message)s")
    os.umask(0o077)
    standby = Standby(json.loads(args.policy.read_text()))
    with standby.state.with_name("reconcile.lock").open("a") as lock:
        fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        while True:
            try:
                standby.tick(time.time())
            except (OSError, ValueError, KeyError, subprocess.SubprocessError) as failure:
                LOG.warning("Standby reconciliation deferred: %s", type(failure).__name__)
            time.sleep(5)


if __name__ == "__main__":
    main()
