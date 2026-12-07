"""Prepare independent workspaces and grade a completed run inside a sandbox."""

import argparse
import hashlib
import json
from pathlib import Path
import shutil
import subprocess
import sys
import tempfile
import time

from cases import CASES


def digest(content):
    return hashlib.sha256(content).hexdigest()


def fixture_hashes(files):
    return {name: digest(content.encode()) for name, content in files.items()}


def grader_version(files, checks):
    spec = {"fixtures": fixture_hashes(files), "checksSha256": digest(checks.encode()),
            "runnerSha256": digest(Path(__file__).read_bytes())}
    return digest(json.dumps(spec, sort_keys=True).encode())


def fingerprint(root):
    entries = {}
    for path in sorted(root.rglob("*")):
        if path.is_symlink():
            raise ValueError(f"Symbolic link in workspace: {path.relative_to(root)}")
        if path.is_file():
            entries[path.relative_to(root).as_posix()] = digest(path.read_bytes())
    return entries


def write_json(path, data):
    path.write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def prepare(root, case, files, prompt, version):
    root.mkdir(parents=True)
    for group in ("A", "B", "C"):
        workspace = root / group / "workspace"
        workspace.mkdir(parents=True)
        for name, content in files.items():
            (workspace / name).write_bytes(content.encode())
    (root / "task.md").write_bytes((prompt + "\n").encode())
    write_json(root / "initial.json", {"case": case, "files": fixture_hashes(files),
                                      "promptSha256": digest((prompt + "\n").encode()),
                                      "graderVersion": version})


def grade(root, case, group, original, checks, timeout, initial, version):
    attempt = root / group
    workspace = attempt / "workspace"
    before = fingerprint(workspace)
    history = attempt / "grades" / version
    history.mkdir(parents=True, exist_ok=True)
    receipt = Path(tempfile.mkdtemp(prefix="run-", dir=history))
    started = time.monotonic()
    with tempfile.TemporaryDirectory(prefix="coding-benchmark-") as folder:
        folder = Path(folder)
        shutil.copytree(workspace, folder / "workspace")
        for name, content in original.items():
            (folder / f"original-{name}").write_bytes(content.encode())
        runner = folder / "verify.py"
        runner.write_text("import os, sys\nsys.path.insert(0, os.getcwd())\n" + checks, encoding="utf-8")
        with (receipt / "verification.log").open("wb") as log:
            try:
                run = subprocess.run([sys.executable, "-I", "-B", str(runner)], cwd=folder / "workspace",
                                     stdout=log, stderr=subprocess.STDOUT, timeout=timeout)
                exit_code, status = run.returncode, "PASSED" if run.returncode == 0 else "FAILED"
            except subprocess.TimeoutExpired:
                exit_code, status = None, "TIMEOUT"
    assert before == fingerprint(workspace), "Grading modified the agent workspace"
    result = {"case": case, "group": group, "status": status, "exitCode": exit_code,
              "graderVersion": version, "initialGraderVersion": initial.get("graderVersion"),
              "promptSha256": initial["promptSha256"], "pythonVersion": sys.version.split()[0],
              "verificationLogSha256": digest((receipt / "verification.log").read_bytes()),
              "verificationSeconds": round(time.monotonic() - started, 3), "files": before}
    write_json(receipt / "verification.json", result)
    print(json.dumps({**{key: value for key, value in result.items() if key != "files"},
                      "receipt": str(receipt / "verification.json")}))
    return 0 if status == "PASSED" else 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("action", choices=("prepare", "grade"))
    parser.add_argument("case", choices=CASES)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--group", choices=("A", "B", "C"))
    parser.add_argument("--timeout", type=int, default=30)
    args = parser.parse_args()
    prompt, files, checks = CASES[args.case]
    version = grader_version(files, checks)
    if args.action == "prepare":
        prepare(args.directory, args.case, files, prompt, version)
        return 0
    if not args.group or args.timeout <= 0:
        parser.error("grade requires --group and a positive timeout")
    initial = json.loads((args.directory / "initial.json").read_text(encoding="utf-8"))
    if initial["case"] != args.case:
        parser.error("case does not match the prepared workspace")
    if initial["files"] != fixture_hashes(files):
        parser.error("current grader fixtures differ from the prepared workspace")
    if initial["promptSha256"] != digest((args.directory / "task.md").read_text(encoding="utf-8").encode()):
        parser.error("task instructions differ from the prepared workspace")
    if initial["promptSha256"] != digest((prompt + "\n").encode()):
        parser.error("current task instructions differ from the prepared workspace")
    return grade(args.directory, args.case, args.group, files, checks, args.timeout, initial, version)


if __name__ == "__main__":
    sys.exit(main())
