"""Run isolated VS Code Cline trial profiles with bounded concurrency."""
import argparse
from concurrent.futures import ThreadPoolExecutor
import json
import os
from pathlib import Path
from shutil import copytree
import subprocess
import sys
from threading import Event, Thread

from analysis_artifact_ready import watch
from analysis_session_catalog import artifact, build_catalog, load, stage_inputs, validate_plan, write


def stage_worker(trial, job, config, dependencies):
    workspace = trial / "A"
    stage_inputs(config.entries, config.input_root, workspace, job["source_dataset_ids"])
    (workspace / "task-skill.md").write_bytes(config.worker_skill.read_bytes())
    subprocess.run([sys.executable, str(config.initializer), "input/catalog.json", "--presentation", "png"],
                   cwd=workspace, stdout=subprocess.DEVNULL, check=True)
    if dependencies:
        scoped = set(job["source_dataset_ids"])
        if any(not set(dependency["job"]["source_dataset_ids"]) <= scoped for dependency in dependencies):
            raise ValueError("Dependency results require the same source authorization")
        build_catalog([dependency["job"] for dependency in dependencies], {
            dependency["job"]["task_id"]: {
                "workspace": dependency["workspace"], "receipt": dependency["receipt"],
            }
            for dependency in dependencies
        }, workspace / "dependencies")
    message = {"objective": job["objective"], "expected_metrics": job["expected_metrics"],
               "dimensions": job["dimensions"], "depends_on": job["depends_on"]}
    (trial / "prompt.txt").write_text(
        config.user_task.read_text(encoding="utf-8-sig").strip()
        + "\n\nRead task-skill.md and use the session's scoped input/catalog.json. "
        + ("Earlier job artifacts are in dependencies/result_catalog.json. "
           "They have no independent assessment unless explicitly recorded. " if dependencies else "")
        + "Job: " + json.dumps(message, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )


def run(job, config, dependencies):
    trial = config.root / job["task_id"]
    if config.input_root:
        stage_worker(trial, job, config, dependencies)
    target = trial / "profile/cline/data"
    target.mkdir(parents=True)
    copytree(config.template / "settings", target / "settings")
    relay_token = config.relay_token.read_text().strip()
    write(target / "secrets.json", {"openAiApiKey": relay_token})
    write(target / "settings/cline_mcp_settings.json", {"mcpServers": {}})
    endpoint = f"http://127.0.0.1:{config.port}/{job['task_id']}/v1"
    file = target / "settings/providers.json"
    providers = load(file)
    providers["providers"]["openai-compatible"]["settings"].update(apiKey=relay_token, baseUrl=endpoint)
    write(file, providers)
    state = load(config.template / "globalState.json")
    state.update(openAiBaseUrl=endpoint, planModeOpenAiModelId=config.model, actModeOpenAiModelId=config.model)
    write(target / "globalState.json", state)
    monitor = None
    stop = Event()
    environment = {**os.environ, "CLINE_AB_DEADLINE_SECONDS": str(job.get("seconds", 180)),
                   "CLINE_AB_ARTIFACT_STOP": "1" if job.get("artifact_stop") else "0"}
    if "deadline_epoch_ms" in job:
        environment["CLINE_AB_ABSOLUTE_DEADLINE_MS"] = str(job["deadline_epoch_ms"])
    if "artifact_contract" in job:
        monitor = Thread(target=watch, args=(trial, job["artifact_contract"], stop))
        monitor.start()
    try:
        with (trial / "desktop.log").open("wb") as log:
            code = subprocess.run(
                ["node", str(config.probe), str(config.extension), str(config.desktop), str(trial / "profile"), str(trial)],
                env=environment, stdout=log, stderr=log, check=False,
            ).returncode
    finally:
        stop.set()
        if monitor:
            monitor.join()
    ended = trial / "desktop-ui-ended.json"
    failure = trial / "desktop-ui-failure.json"
    available = False
    if requested := job.get("result"):
        try:
            artifact(trial / "A", requested)
            available = True
        except (FileNotFoundError, ValueError):
            pass
    session_files = list(target.glob("sessions/*/*.messages.json"))
    terminal = False
    if code == 0 and ended.is_file() and len(session_files) == 1:
        history = load(session_files[0])["messages"]
        terminal = bool(history and history[-1]["role"] == "assistant"
                        and any(part.get("type") == "text" for part in history[-1]["content"])
                        and all(part.get("type") != "tool_use" for part in history[-1]["content"]))
    record = {"task_id": job["task_id"], "exit_code": code, "result": requested if available else None,
              "status": "SUCCEEDED" if available and terminal else "PARTIAL" if available else "FAILED"}
    started = trial / "desktop-ui-started.json"
    if started.is_file():
        record["started_at"] = load(started).get("startedAt")
    finished = ended if ended.is_file() else failure
    elapsed = load(finished).get("elapsedSeconds") if finished.is_file() else None
    record["elapsed_seconds"] = elapsed
    native = load(ended).get("nativeStatus") if ended.is_file() else None
    if native == "artifact_ready" and available and (trial / "artifact-ready.json").is_file():
        record["status"] = "ARTIFACT_READY"
    record["termination"] = "artifact_ready" if record["status"] == "ARTIFACT_READY" else (
        "native_completed" if terminal else "other")
    if native in {"cancelled", "aborted"}:
        record["status"] = "CANCELLED"
        record["termination"] = "native_cancelled"
    if failure.is_file() and elapsed is not None and elapsed >= job.get("seconds", 180):
        record["status"] = "TIMED_OUT"
        record["termination"] = "timeout"
    write(trial / "trial-receipt.json", record)
    print(json.dumps(record), flush=True)
    return record


def main():
    p = argparse.ArgumentParser(description=__doc__)
    for name in ("root", "plan", "catalog", "template", "relay-token", "probe", "extension", "desktop"):
        p.add_argument("--" + name, type=Path, required=True)
    p.add_argument("--model", required=True)
    for name in ("input-root", "initializer", "worker-skill", "user-task"):
        p.add_argument("--" + name, type=Path)
    p.add_argument("--port", type=int, default=18432)
    p.add_argument("--concurrency", type=int, choices=(1, 2, 3), default=3)
    config = p.parse_args()
    config.root = config.root.resolve()
    staging = (config.input_root, config.initializer, config.worker_skill, config.user_task)
    if any(staging) and not all(staging):
        p.error("Automatic staging requires input-root, initializer, worker-skill and user-task")
    if config.initializer:
        config.initializer = config.initializer.resolve(strict=True)
    config.entries = load(config.catalog)["datasets"]
    authorized = {row["datasetReference"] for row in config.entries}
    jobs = validate_plan(load(config.plan), authorized)
    completed = {}
    pending = {job["task_id"]: job for job in jobs}
    by_id = pending.copy()
    with ThreadPoolExecutor(max_workers=config.concurrency) as pool:
        while pending:
            ready = [job for job in pending.values() if all(dep in completed for dep in job["depends_on"])]
            active = []
            for job in ready:
                if any(completed[dep]["status"] not in {"SUCCEEDED", "ARTIFACT_READY"} for dep in job["depends_on"]):
                    key = job["task_id"]
                    completed[key] = {"task_id": key, "status": "BLOCKED"}
                    write(config.root / key / "trial-receipt.json", completed[key])
                else:
                    active.append(job)
            futures = []
            for job in active:
                dependencies = [
                    {"job": by_id[key], "receipt": completed[key], "workspace": config.root / key / "A"}
                    for key in job["depends_on"]
                ]
                futures.append(pool.submit(run, job, config, dependencies))
            for job, future in zip(active, futures):
                key = job["task_id"]
                try:
                    completed[key] = future.result()
                except (OSError, ValueError, KeyError, TypeError, subprocess.CalledProcessError) as error:
                    completed[key] = {"task_id": key, "status": "FAILED", "error_class": type(error).__name__}
                    write(config.root / key / "trial-receipt.json", completed[key])
            for job in ready:
                del pending[job["task_id"]]
    write(config.root / "scheduler-results.json", completed)


if __name__ == "__main__":
    main()
