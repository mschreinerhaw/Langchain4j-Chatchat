"""Plot measured numeric result fields with Matplotlib's offline renderer."""
from collections import defaultdict
import json
import math
from pathlib import Path


def measured_points(document):
    metrics = document.get("metrics", {})
    if isinstance(metrics, dict) and metrics:
        candidates = ((key, value, value.get("scope")) for key, value in metrics.items()
                      if isinstance(value, dict) and value.get("status") == "measured")
    else:
        candidates = ((metric["metricId"], metric, metric.get("timeScope"))
                      for metric in document.get("evidenceBoundResults", {}).get("metrics", [])
                      if metric.get("status") == "VERIFIED")
    groups = defaultdict(list)
    for key, metric, scope in candidates:
        value = metric.get("value")
        if type(value) in (int, float) and math.isfinite(value) and metric.get("unit") and scope:
            groups[(str(metric["unit"]), str(scope))].append({"metricId": key, "value": value})
    return groups


def write_charts(document, directory: Path):
    groups = measured_points(document)
    if not groups:
        return
    from matplotlib.backends.backend_agg import FigureCanvasAgg
    from matplotlib.figure import Figure

    directory.mkdir(parents=True, exist_ok=True)
    manifest = []
    for index, ((unit, scope), points) in enumerate(groups.items(), 1):
        figure = Figure(figsize=(9, max(2.6, len(points) * 0.38 + 1.4)), layout="constrained")
        FigureCanvasAgg(figure)
        axes = figure.subplots()
        bars = axes.barh([point["metricId"] for point in points],
                         [point["value"] for point in points], color="#286b89")
        axes.bar_label(bars, padding=4)
        axes.set_title(f"Calculated values · {scope}")
        axes.set_xlabel(unit)
        axes.margins(x=0.15)
        name = f"metrics-{index:02d}.png"
        figure.savefig(directory / name, dpi=140)
        manifest.append({"path": name, "unit": unit, "scope": scope, "points": points})
    (directory / "chart-data.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=2), encoding="utf-8")
