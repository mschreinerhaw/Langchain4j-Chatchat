"""Install the image-pinned starter into an already authorized Native workspace."""

import json
from hashlib import sha256
from importlib.metadata import version
from pathlib import Path
from shutil import copytree
from tempfile import TemporaryDirectory
import sys

from analysis_sdk import AnalysisContext, AnalysisError

sys.path.insert(0, str(Path(__file__).resolve().parent))
from dataset_catalog import describe_dataset


def initialize(workspace: Path, context_folder=None):
    ctx = AnalysisContext.from_task(workspace)
    work = workspace / "work"
    if work.resolve() != work:
        raise ValueError("Invalid starter destination")
    work.mkdir(exist_ok=True)
    target = work / "analysis"
    if target.is_symlink() or (target.exists() and not target.is_dir()):
        raise ValueError("Invalid existing starter destination")
    if target.exists():
        return {"status": "EXISTING", "path": "work/analysis", "snapshot": ctx.snapshot_id}

    entries = ctx.list_datasets()
    discovery = ctx.analysis_programs or {}
    # Bound eager profiling independently of the task's ordinary data resource budget.
    budget = 4 * 1024 * 1024
    profiles = []
    catalog = []
    for entry in entries:
        evidence = ctx.evidence(entry.id)
        status = "DEFERRED"
        if entry.size <= budget and entry.row_count <= 25_000:
            budget -= entry.size
            try:
                evidence["profile"] = ctx.profile(ctx.load_dataset(entry.id))
                status = "PROFILED"
            except AnalysisError as error:
                evidence["errorCode"] = error.code
                status = "UNAVAILABLE"
        profiles.append({**evidence, "profileStatus": status})
        catalog.append(describe_dataset(ctx, entry))

    with TemporaryDirectory(prefix=".analysis-", dir=work) as scratch:
        project = Path(scratch) / "project"
        copytree(Path(__file__).resolve().parents[1] / "templates" / "analysis", project)
        (project / "business").mkdir(exist_ok=True)
        runner = Path(__file__).resolve().with_name("framework.py")
        (project / "analysis.py").write_text(
            '"""Starter-owned entry point. Business code belongs in business/metrics.py."""\n'
            'import runpy\n\n'
            f'runpy.run_path({str(runner)!r}, run_name="__main__")\n',
            encoding="utf-8",
        )
        documents = {
            "task.json": {"taskId": discovery.get("taskId"), "snapshot": ctx.snapshot_id},
            "catalog.json": {"datasets": catalog, "analysisPrograms": discovery},
            "data_profile.json": {"datasets": profiles},
        }
        for name, data in documents.items():
            (project / name).write_text(json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        project.rename(target)

    disclosed = []
    if context_folder:
        context = workspace / context_folder
        if context.parent.resolve() != context.parent or context.parent.parent != workspace / ".agents/skills":
            raise ValueError("Invalid analysis Skill context destination")
        context.mkdir()
        for name in documents:
            content = (target / name).read_bytes()
            file = context / name
            file.write_bytes(content)
            disclosed.append({"path": file.relative_to(workspace).as_posix(),
                              "size": len(content), "sha256": sha256(content).hexdigest()})
    return {"status": "READY", "path": "work/analysis", "snapshot": ctx.snapshot_id,
            "datasets": len(entries), "profiledDatasets": sum(p["profileStatus"] == "PROFILED" for p in profiles),
            "disclosed": disclosed,
            "frameworks": {name: version(name) for name in ("kedro", "ibis-framework", "duckdb", "polars", "plotly")}}


if __name__ == "__main__":
    print(json.dumps(initialize(Path.cwd(), sys.argv[1] if len(sys.argv) == 2 else None), ensure_ascii=False))
