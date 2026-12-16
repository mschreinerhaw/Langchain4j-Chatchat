"""Check two downloaded three-file order dashboards in the same disposable OCI environment."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess
import re


def bundle(folder, names):
    if not isinstance(names, list) or not 1 <= len(names) <= 17:
        raise ValueError("Specify the entry HTML and up to 16 local assets")
    root = folder.resolve(strict=True)
    files = {}
    remaining = 2 * 1024 * 1024
    for name in names:
        if not isinstance(name, str) or not re.fullmatch(r"(?:[\w-]+/)*[\w-][\w.-]*\.(html|css|m?js|json|svg)", name):
            raise ValueError("Invalid local web resource")
        source = root / name
        if source.resolve(strict=True) != source or not source.is_file() or source.stat().st_nlink != 1:
            raise ValueError("Expected an unlinked project file")
        with source.open("rb") as stream:
            data = stream.read(remaining + 1)
        remaining -= len(data)
        if remaining < 0:
            raise ValueError("Project exceeds browser preview budget")
        files["output/" + name] = data.decode("utf8")
    return files


def check(folder, image, keyboard=False, scenario=None):
    steps = [{"action": action, "selector": selector, "value": value} for action, selector, value in [
        ("click", "#add", ""), ("text", "#total", "合计 36 元"), ("chart", "#chart", ""),
        ("click", "#add", ""), ("text", "#total", "合计 72 元"), ("click", "#clear", ""),
        ("text", "#total", "合计 0 元")]]
    if keyboard:
        steps.extend(dict(action=a, selector=s, value=v) for a, s, v in [
            ("press", "#add", "Enter"), ("exact", "#total", steps[1]["value"]),
            ("press", "#add", "Space"), ("exact", "#total", steps[4]["value"]),
            ("press", "#clear", "Enter"), ("exact", "#total", steps[6]["value"])])
    names = ["index.html", "app.css", "app.js"]
    if scenario is not None:
        names, steps = scenario["files"], scenario["steps"]
        if not isinstance(steps, list) or not 1 <= len(steps) <= 40:
            raise ValueError("Provide 1-40 browser steps")
    files = bundle(folder, names)
    if not names[0].endswith(".html"):
        raise ValueError("First file must be the entry page")
    for viewport in ("desktop", "tablet", "phone"):
        payload = dict(path="output/" + names[0], files=files, steps=steps, viewport=viewport)
        command = ["docker", "run", "--pull=never", "--rm", "-i", "--init", "--network", "none",
                   "--read-only", "--cap-drop", "ALL", "--security-opt", "no-new-privileges",
                   "--user", "10001:10001", "--cpus", "0.5", "--memory", "512m", "--pids-limit", "64",
                   "--tmpfs", "/tmp:rw,nosuid,nodev,size=32m,mode=1777", "--entrypoint", "/usr/bin/timeout",
                   image, "--kill-after=2s", "30s", "/usr/local/bin/node",
                   "/opt/runtime-os/coding-node/service/src/browser-preview.mjs"]
        receipt = json.loads(subprocess.check_output(command, input=json.dumps(payload).encode(), timeout=45))
        receipt.pop("data", None)
        receipt.update(project=folder.name, files={k: hashlib.sha256(v.encode()).hexdigest() for k,v in files.items()})
        print(json.dumps(receipt, ensure_ascii=True), flush=True)
        yield receipt["status"] == "PASSED" and len(receipt["results"]) == len(steps)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folders", type=Path, nargs=2)
    parser.add_argument("--image", required=True, help="Trusted local OpenCode Worker image")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--keyboard", action="store_true", help="Also test keyboard activation and exact amounts")
    mode.add_argument("--scenario", type=Path, help="JSON files (entry first) and browser steps shared by both projects")
    args = parser.parse_args()
    scenario = json.loads(args.scenario.read_bytes()) if args.scenario else None
    checks = [result for folder in args.folders for result in check(folder, args.image, args.keyboard, scenario)]
    raise SystemExit(0 if all(checks) else 1)
