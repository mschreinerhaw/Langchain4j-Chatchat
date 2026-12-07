"""Run the Codex CLI on a prepared C workspace with a bounded wall-clock budget."""

import argparse
import json
import os
from pathlib import Path
import signal
import subprocess
import time


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("directory", type=Path)
    parser.add_argument("--cli", required=True, type=Path)
    parser.add_argument("--timeout", type=int, default=180)
    args = parser.parse_args()
    if args.timeout <= 0:
        parser.error("--timeout must be positive")
    root = args.directory.resolve()
    group = root / "C"
    workspace = group / "workspace"
    prompt = (root / "task.md").read_bytes()
    command = [str(args.cli.resolve()), "exec", "--skip-git-repo-check", "--ephemeral",
               "--sandbox", "workspace-write", "--json", "-C", str(workspace), "-"]
    started = time.monotonic()
    env = {**os.environ, "GIT_CEILING_DIRECTORIES": str(group)}
    windows = os.name == "nt"
    process_group = {"creationflags": subprocess.CREATE_NEW_PROCESS_GROUP} if windows else {"start_new_session": True}
    with (group / "events.jsonl").open("xb") as events, (group / "stderr.log").open("xb") as errors:
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=events, stderr=errors,
                              cwd=workspace, env=env, **process_group) as run:
            try:
                run.communicate(input=prompt, timeout=args.timeout)
                status, code = ("FINISHED" if run.returncode == 0 else "CLI_ERROR"), run.returncode
            except subprocess.TimeoutExpired:
                if run.poll() is None:
                    if windows:
                        subprocess.run(["taskkill", "/PID", str(run.pid), "/T", "/F"],
                                       stdout=errors, stderr=subprocess.STDOUT, timeout=10, check=False)
                    else:
                        try:
                            os.killpg(run.pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                run.wait(timeout=10)
                status, code = "TIMEOUT", None
    result = {"exitCode": code, "status": status, "elapsedSeconds": round(time.monotonic() - started, 3)}
    (group / "execution.json").write_text(json.dumps(result, indent=2) + "\n", encoding="utf-8")
    print(json.dumps(result))
    return 0 if code == 0 else 1


if __name__ == "__main__":
    raise SystemExit(main())
