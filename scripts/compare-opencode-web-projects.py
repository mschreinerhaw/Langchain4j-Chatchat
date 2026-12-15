"""Check two downloaded three-file order dashboards in the same disposable OCI environment."""
import argparse
import hashlib
import json
from pathlib import Path
import subprocess


def check(folder, image):
    files = {"output/" + name: (folder / name).read_text("utf8") for name in ("index.html", "app.css", "app.js")}
    steps = [{"action": action, "selector": selector, "value": value} for action, selector, value in [
        ("click", "#add", ""), ("text", "#total", "合计 36 元"), ("chart", "#chart", ""),
        ("click", "#add", ""), ("text", "#total", "合计 72 元"), ("click", "#clear", ""),
        ("text", "#total", "合计 0 元")]]
    for viewport in ("desktop", "tablet", "phone"):
        payload = dict(path="output/index.html", files=files, steps=steps, viewport=viewport)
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
    args = parser.parse_args()
    checks = [result for folder in args.folders for result in check(folder, args.image)]
    raise SystemExit(0 if all(checks) else 1)
