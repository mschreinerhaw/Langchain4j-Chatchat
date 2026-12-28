"""Recompute descriptive SQL repeat baselines from redacted original-task runs."""
import json
from collections import Counter
from pathlib import Path
from statistics import median

root = Path(__file__).resolve().parent
# Same question, model, snapshot set and hour budget, with Java verification records.
# Exclude targeted probes, startup failures without calls and changed snapshot sets.
groups = {"reliability-221": ["RelA", "RelB2", "RelC", "RelD"],
          "analysis-command-221": ["GuideA", "GuideB", "GuideC", "GuideD", "GuideE2", "GuideF2"]}
runs = []
seen = set()
for folder, names in groups.items():
    for name in names:
        path = root / folder
        data = json.loads((path / (name + ".json")).read_text(encoding="utf8"))
        assert data["task"] not in seen
        seen.add(data["task"])
        assert data["models"] == ["qwen3.8-27b"] and int(data["budget"]) == 3600
        assert sorted(data["snapshots"]) == ["51e1e940a014", "5daee834c305", "75a8a15a02a5"]
        events = [e for e in data["events"] if e["type"] == "tool.started"]
        args = [e["arg"] for e in events if e["tool"] == "runtime_python_analysis_query"]
        assert all(args)
        verified = json.loads((path / (name + "-verify.json")).read_text(encoding="utf8"))
        external = [e for e in verified["upstream"] if e["tool"].startswith(("market_get_", "web_"))]
        counts = Counter(e["java"] for e in external)
        row = dict(name=name, status=data["platformStatus"], sql=len(args), distinct=len(set(args)),
                   repeats=len(args)-len(set(args)), peak=max(Counter(args).values(), default=0),
                   returned=counts["RETURNED"], empty=counts["EMPTY_PAGE"], denied=counts["BUDGET_EXHAUSTED"])
        runs.append(row)
        print(*row.values())
success = [r for r in runs if r["status"] == "SUCCESS" and r["sql"]]
for key in ("sql", "distinct", "repeats", "peak", "returned"):
    print(key, median(row[key] for row in success))
