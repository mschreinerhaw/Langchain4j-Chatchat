"""Run one task-owned Kedro node against exact authorized dataset references."""

import argparse
import json
from pathlib import Path
from tempfile import NamedTemporaryFile

from analysis_sdk import AnalysisContext
from kedro.io import DataCatalog, MemoryDataset
from kedro.pipeline import node, pipeline
from kedro.runner import SequentialRunner

from business_analysis import describe_dataset


def run(workspace, dataset_refs):
    ctx = AnalysisContext.from_task(workspace)
    workflow = pipeline([node(describe_dataset, "snapshot", "summary", name="describe_dataset")])
    rows = []
    for ref in dict.fromkeys(dataset_refs):
        snapshot = ctx.load_dataset(ref)
        catalog = DataCatalog({"snapshot": MemoryDataset(snapshot, copy_mode="assign"),
                               "summary": MemoryDataset()})
        SequentialRunner().run(workflow, catalog)
        rows.append({"datasetReference": ref, **catalog.load("summary")})
    return {"title": "数据概况与完整性检查", "rows": rows,
            "evidenceReferences": [item["datasetReference"] for item in rows],
            "evidence": [ctx.evidence(item["datasetReference"]) for item in rows],
            "limitations": ["空值数描述授权快照，未评估业务字段定义或数据来源覆盖率。"]}


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--dataset", action="append", required=True, help="Exact authorized dataset reference")
    args = parser.parse_args()
    project = Path(__file__).resolve().parent
    result = run(project.parents[1], args.dataset)
    with NamedTemporaryFile(mode="w", encoding="utf-8", dir=project, delete=False) as output:
        json.dump(result, output, ensure_ascii=False, indent=2, allow_nan=False)
        output.write("\n")
    Path(output.name).replace(project / "analysis-result.json")
