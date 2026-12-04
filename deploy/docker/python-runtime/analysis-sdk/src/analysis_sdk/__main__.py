import argparse
import json
import platform

from . import AnalysisContext, AnalysisError, __version__


def main():
    parser = argparse.ArgumentParser(description="Inspect authorized analysis input")
    parser.add_argument("--workspace", default=".")
    parser.add_argument("--dataset", help="Profile one exact dataset reference")
    args = parser.parse_args()
    try:
        ctx = AnalysisContext.from_task(args.workspace)
        result = {"sdkVersion": __version__, "pythonVersion": platform.python_version(),
                  "inputSnapshotVersion": ctx.snapshot_id}
        if args.dataset:
            result.update(evidence=ctx.evidence(args.dataset),
                          profile=ctx.profile(ctx.load_dataset(args.dataset)))
        else:
            result["datasets"] = [entry.model_dump(mode="json")
                                  for entry in ctx.list_datasets()]
        print(json.dumps(result, ensure_ascii=False))
    except AnalysisError as error:
        print(json.dumps({"code": error.code, "detail": error.detail}, ensure_ascii=False))
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
