from html import escape
import json
from pathlib import Path
from shutil import copyfile


def chart_markup(charts):
    sections = []
    for i, chart in enumerate(charts):
        key = f"chart-{i}"
        payload = json.dumps(chart, ensure_ascii=False, allow_nan=False).replace("<", "\\u003c")
        sections.append(f'<section><h2>{escape(chart["title"])}</h2>'
                        f'<div class="chart" data-chart="{key}"></div>'
                        f'<script type="application/json" id="{key}">{payload}</script></section>')
    return "".join(sections)


def write_report(document, target):
    target.parent.mkdir(parents=True, exist_ok=True)
    if document.get("charts"):
        source = Path(__file__).with_name("assets")
        assets = target.parent / "assets"
        assets.mkdir(exist_ok=True)
        for name in ("echarts.min.js", "report.js"):
            copyfile(source / name, assets / name)
    target.write_text(render(document), encoding="utf-8")


def render(document):
    sections = []
    for module in document["modules"]:
        title = escape(module["source_id"])
        status = escape(module["status"])
        notes = module["findings"] + module["limitations"] if status == "SUCCEEDED" else []
        if module["error"]:
            notes.append(module["error"])
        items = "".join(f"<li>{escape(note)}</li>" for note in notes)
        sections.append(f"<section><h2>{title}</h2><p>{status}</p><ul>{items}</ul></section>")
    metrics = document.get("evidenceBoundResults", {}).get("metrics", [])
    charts = document.get("charts", [])
    notice = '<p role="status">阶段性报告 · 分析或交付尚未完成</p>' if document.get("analysisStatus") in {"PARTIAL", "IN_PROGRESS"} else ""
    rows = []
    for metric in metrics:
        key = escape(metric["metricId"], quote=True)
        value = metric.get("value") if metric.get("status") == "VERIFIED" else None
        display = ("—" if value is None else json.dumps(value) if isinstance(value, bool) else str(value))
        status = escape(metric["status"], quote=True)
        rows.append(f'<tr><th>{key}</th><td><span data-metric-id="{key}" '
                    f'data-metric-status="{status}">{escape(display)}</span></td><td>{status}</td></tr>')
    return ('<!doctype html><html lang="zh-CN"><meta charset="utf-8">'
            '<meta name="viewport" content="width=device-width,initial-scale=1"><title>分析报告</title>'
            '<style>body{font:16px system-ui;margin:2rem auto;padding:0 1rem;max-width:70rem}'
            'table{border-collapse:collapse;width:100%;overflow-wrap:anywhere}'
            'th,td{padding:.65rem;text-align:left;border-bottom:1px solid #ccd}.chart{height:24rem}</style>'
            '<main><h1>分析报告</h1>' + notice + '<table><thead><tr><th>指标</th><th>值</th><th>状态</th></tr></thead>'
            '<tbody>' + "".join(rows) + '</tbody></table>' + "".join(sections) + chart_markup(charts) + '</main>'
            + ('<script src="assets/echarts.min.js"></script><script src="assets/report.js"></script>' if charts else '')
            + '</html>')
