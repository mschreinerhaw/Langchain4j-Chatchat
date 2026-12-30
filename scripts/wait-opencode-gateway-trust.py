"""Passive post-deploy check for hosts using the ros21 HTTPS gateway trust timer."""
import argparse
import json
import subprocess
import time
from datetime import datetime
from pathlib import Path


def latest_report():
    rows = subprocess.check_output([
        "journalctl", "-u", "ros21-gateway-trust.service", "-n", "60",
        "--no-pager", "--output=cat",
    ], text=True)
    for row in reversed(rows.splitlines()):
        try:
            event = json.loads(row)
        except ValueError:
            continue
        if isinstance(event, dict) and "clients" in event:
            return event
    return {}


def ready(config, report):
    if not config["url"].startswith("https://") or report.get("url") != config["url"]:
        return False
    for role in ("api", "mcp"):
        if report.get("clients", {}).get(role) != "trusted":
            return False
        raw = subprocess.check_output([
            "docker", "inspect", "--type", "container", "--format", "{{json .State}}",
            config[role],
        ], text=True)
        state = json.loads(raw)
        if not state["Running"] or state.get("Health", {}).get("Status") != "healthy":
            return False
        started = datetime.fromisoformat(state["StartedAt"].replace("Z", "+00:00"))
        if report.get("checkedAt", 0) <= started.timestamp() * 1000:
            return False
    return True


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--config", type=Path, default=Path("/opt/ros21-gateway-trust/config.json"))
    parser.add_argument("--timeout", type=int, default=480)
    args = parser.parse_args()
    deadline = time.monotonic() + args.timeout
    while time.monotonic() < deadline:
        config = json.loads(args.config.read_text())
        report = latest_report()
        if ready(config, report):
            print("API and MCP healthy, HTTPS trust verified after latest startup", report["checkedAt"])
            return
        time.sleep(5)
    raise SystemExit("Gateway trust pending. Do not submit a model task yet.")


if __name__ == "__main__":
    main()
