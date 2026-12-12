"""Preview or reclaim stopped, explicitly labelled Runtime OS test containers."""

import argparse
from datetime import datetime, timedelta, timezone
import json
import re
import subprocess

LABEL = "runtime-os.test."
PURPOSES = {"fixture", "smoke", "benchmark", "ui-preview"}
NAMESPACE_FIELDS = ("NetworkMode", "PidMode", "IpcMode")
TOKEN = re.compile(r"[a-zA-Z0-9][a-zA-Z0-9_.-]{0,127}")


def docker(*args):
    return subprocess.check_output(("docker", *args), text=True, timeout=30).strip()


def inventory():
    ids = docker("container", "ls", "--all", "--quiet", "--no-trunc").splitlines()
    return [
        item
        for start in range(0, len(ids), 50)
        for item in json.loads(docker("container", "inspect", *ids[start:start + 50]))
    ]


def plan(containers, project, task, before):
    references = set()
    for item in containers:
        config = item["HostConfig"]
        for field in NAMESPACE_FIELDS:
            mode = config.get(field) or ""
            if mode.startswith("container:"):
                references.add(mode.split(":", 1)[1].lstrip("/"))
        for field in ("Links", "VolumesFrom"):
            for reference in config.get(field) or []:
                references.add(reference.split(":", 1)[0].lstrip("/"))

    candidates = []
    for item in containers:
        labels = item["Config"].get("Labels") or {}
        config = item["HostConfig"]
        name = item["Name"].lstrip("/")
        identifier = item["Id"]
        if item["State"]["Status"] not in {"exited", "dead"}:
            continue
        if item.get("Mounts") or config.get("PortBindings") or config.get("AutoRemove"):
            continue
        if any(name == reference or identifier.startswith(reference) for reference in references if reference):
            continue
        if any(labels.get(LABEL + field) != value for field, value in (
            ("environment", "test"), ("project", project), ("task", task),
        )):
            continue
        batch = labels.get(LABEL + "batch", "")
        revision = labels.get(LABEL + "commit", "")
        purpose = labels.get(LABEL + "purpose")
        if not TOKEN.fullmatch(batch) or not re.fullmatch(r"[0-9a-f]{40}", revision) or purpose not in PURPOSES:
            continue
        finished = item["State"].get("FinishedAt", "")
        if not finished or finished.startswith("0001-"):
            continue
        if datetime.fromisoformat(finished[:19] + "+00:00") > before:
            continue
        candidates.append({
            "id": identifier, "name": name, "batch": batch, "commit": revision,
            "purpose": purpose, "created": item["Created"], "finished": finished,
        })
    return sorted(candidates, key=lambda item: item["name"])


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True)
    parser.add_argument("--task", required=True)
    parser.add_argument("--min-age-minutes", type=int, default=60)
    parser.add_argument("--apply", action="store_true")
    args = parser.parse_args()
    if not TOKEN.fullmatch(args.project) or not TOKEN.fullmatch(args.task) or args.min_age_minutes < 1:
        parser.error("Expected valid project and task identifiers and a positive retention window")
    cutoff = datetime.now(timezone.utc) - timedelta(minutes=args.min_age_minutes)
    selected = plan(inventory(), args.project, args.task, cutoff)
    print(json.dumps({"mode": "apply" if args.apply else "preview", "containers": selected}, indent=2), flush=True)
    if args.apply:
        for item in selected:
            current = plan(inventory(), args.project, args.task, cutoff)
            if item in current:
                # A container started since the last check is rejected by Docker.
                print(docker("container", "rm", item["id"]), flush=True)


if __name__ == "__main__":
    main()
