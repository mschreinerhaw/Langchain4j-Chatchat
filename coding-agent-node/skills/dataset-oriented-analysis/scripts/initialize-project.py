"""Materialize executable dataset skeletons from a Catalog, without reading any data rows."""
from argparse import ArgumentParser
import json
from pathlib import Path
from shutil import copytree, ignore_patterns


STUB = '''from core.analysis_result import ModuleResult
from core.base_dataset import DatasetAnalysis


class Analysis(DatasetAnalysis):
    def validate(self, data):
        pass

    def analyze(self, data):
        return ModuleResult(self.entry["datasetReference"], status="PENDING",
                            limitations=["Business calculation not yet implemented"])
'''


def main():
    parser = ArgumentParser(description=__doc__)
    parser.add_argument("catalog", type=Path)
    parser.add_argument("--dataset", action="append", help="Limit skeletons to specified Catalog IDs")
    parser.add_argument("--presentation", choices=("html", "png"), default="html")
    args = parser.parse_args()
    workspace = Path.cwd()
    catalog = args.catalog.resolve(strict=True).relative_to(workspace)
    entries = json.loads(catalog.read_text(encoding="utf-8-sig"))["datasets"]
    keys = [row["datasetReference"] for row in entries]
    if not keys or len(set(keys)) != len(keys):
        parser.error("Catalog requires distinct dataset references")
    if args.dataset:
        if set(args.dataset) - set(keys):
            parser.error("--dataset must be a Catalog datasetReference")
        keys = [key for key in keys if key in args.dataset]
    target = workspace / "output/source"
    copytree(Path(__file__).resolve().parents[1] / "template", target, ignore=ignore_patterns("__pycache__"))
    plan = {"questions": [], "datasets": [], "relations": []}
    for index, key in enumerate(keys, 1):
        name = f"dataset_{index:02d}"
        (target / "datasets" / f"{name}.py").write_text(STUB, encoding="utf-8")
        plan["datasets"].append({"datasetId": key, "module": f"datasets.{name}:Analysis"})
    (target / "analysis_plan.json").write_text(json.dumps(plan, ensure_ascii=False, indent=2), encoding="utf-8")
    (target / "catalog-path.txt").write_text(catalog.as_posix() + "\n", encoding="utf-8")
    (target / "presentation.txt").write_text(args.presentation + "\n", encoding="utf-8")
    print(json.dumps(plan["datasets"], ensure_ascii=False))


if __name__ == "__main__":
    main()
