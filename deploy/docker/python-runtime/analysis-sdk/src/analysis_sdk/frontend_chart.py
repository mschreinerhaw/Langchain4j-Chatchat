"""One offline chart per call. All data resolution stays inside the authorized SDK."""
import hashlib
import html
import json
import math
import os
import re
import sys
from decimal import Decimal
from pathlib import Path
from tempfile import TemporaryDirectory

from . import AnalysisError, charts, read_table
from .dashboard import read_regular

TYPES = "line bar horizontal_bar stacked_bar pie donut area scatter heatmap radar mixed candlestick waterfall treemap gauge funnel".split()
SINGLE = {"funnel", "pie", "donut", "treemap", "gauge"}
THEMES = {"enterprise-blue": "#206bc4", "financial-light": "#245A81", "dashboard-dark": "#60a5fa"}
VISUAL = Path(__file__).with_name("visual")


def require(ok, message):
    if not ok:
        raise ValueError(message)


def label(value):
    return isinstance(value, str) and value.strip() and len(value) <= 120


def bound_number(value):
    """Only for explicit numeric roles on registered results. Preserve identifiers elsewhere."""
    if isinstance(value, str) and len(value) <= 64 and re.fullmatch(
            r"-?(?:0|[1-9][0-9]*)(?:[.][0-9]+)?", value):
        return Decimal(value)
    return value


def numeric(value):
    if isinstance(value, Decimal):
        if not value.is_finite() or Decimal(str(float(value))) != value:
            raise ValueError("Decimal precision loss. Supply an explicit display precision upstream")
        value = float(value)
    require(type(value) in (int, float) and abs(value) <= 2**53-1 and math.isfinite(value),
            "Expected finite safe numbers. Cast fields explicitly before plotting")
    return value


def resolve(data, kind, reader=read_table):
    require(isinstance(data, dict), "Expected data object")
    if "tableRef" not in data:
        require(set(data) == {"categories", "series"}, "Supply categories and series or tableRef, x, y")
        return data, {"mode": "inline"}
    require(set(data) == {"tableRef", "x", "y"}, "Use tableRef, x and y only")
    ref, x, ys = data["tableRef"], data["x"], data["y"]
    require(isinstance(ref, str) and ref.strip(), "Provide a tableRef or SQL resultTable")
    require(isinstance(ys, list) and 1 <= len(ys) <= 16, "Specify y as a list of fields")
    from .tables import _results
    if isinstance(ref, str) and ref in _results():
        ref = "result:" + ref
    frame = reader(ref)
    require(frame.height <= 2000, "Over 2000 rows. Select an explicit scope with analysis_query")
    columns = frame.columns
    def field(k):
        if type(k) is int and 1 <= k <= len(columns):
            return columns[k-1]
        require(label(k) and k in columns, "Missing field. Use exact names or 1-based positions: " +
                ", ".join(str(i) + "=" + c[:32] for i, c in enumerate(columns[:8], 1)))
        return k
    x, ys = field(x), [field(k) for k in ys]
    require(len(set(ys)) == len(ys), "Specify unique y fields")
    if kind in ("candlestick", "waterfall"):
        require(len(ys) == (4 if kind == "candlestick" else 2),
                "Map y fields in [open,close,low,high] or [start,end] order")
        series = [dict(name=" / ".join(ys), data=[list(row) for row in frame.select(ys).iter_rows()])]
    else:
        series = [dict(name=y, data=frame[y].to_list()) for y in ys]
    if ref.startswith("result:") and kind not in ("candlestick", "waterfall"):
        for item in series:
            item["data"] = [bound_number(v) for v in item["data"]]
    return dict(categories=frame[x].to_list(), series=series), dict(mode="table", tableRef=ref, x=x, y=ys)


REPORT_INTENTS = ("auto","comparison","trend","ranking","composition","relationship","change")


def report_kind(raw, intent):
    """Select presentation only. Never aggregate, reorder or infer that categories form a whole."""
    from datetime import date
    require(intent in REPORT_INTENTS,
            "Use auto, comparison, trend, ranking, composition, relationship or change")
    cats, series = raw["categories"], raw["series"]
    require(isinstance(cats,list) and cats and isinstance(series,list) and series, "Provide categories and series")
    def dated(value):
        if isinstance(value, date):
            return True
        if isinstance(value,str) and re.fullmatch(r"[0-9]{4}-[0-9]{2}(-[0-9]{2})?", value):
            try:
                date.fromisoformat(value if len(value)==10 else value+"-01")
                return True
            except ValueError:
                pass
        return False
    if intent=="relationship":
        return "scatter"
    if intent=="ranking":
        return "horizontal_bar"
    if intent=="trend" and len(cats)>1:
        return "line"
    if intent=="auto" and len(cats)>1 and all(map(dated,cats)):
        labels = list(map(str,cats))
        if labels==sorted(labels):
            return "line"
    if intent=="composition" and len(series)==1 and 2<=len(cats)<=6 and isinstance(series[0],dict):
        values = series[0].get("data")
        if (isinstance(values,list) and len(values)==len(cats) and None not in values
                and all(numeric(v)>=0 for v in values) and sum(v>0 for v in values)>=2):
            return "donut"
    if intent!="change" and (max(len(str(k)) for k in cats)>9 or 7<=len(cats)<=20):
        return "horizontal_bar"
    return "bar"


def prepare(spec, reader=read_table, *, report_intent=None):
    require(isinstance(spec, dict) and not set(spec)-{"chartType", "title", "data", "options", "theme", "fileName"},
            "Use chartType, data, title, theme, options or fileName")
    kind = spec.get("chartType")
    auto = report_intent is not None and kind in (None,"auto")
    require(auto or kind in TYPES, "Unsupported chartType")
    title, theme, opts = spec.get("title", ""), spec.get("theme", "enterprise-blue"), spec.get("options", {})
    require(isinstance(title, str) and len(title) <= 160 and theme in THEMES, "Invalid title or theme")
    require(isinstance(opts, dict) and not set(opts)-{"unit", "format", "labels", "min", "max", "semantic", "roles", "colors"},
            "Allowed options: unit, format, labels, min, max, semantic, roles, colors")
    require(opts.get("semantic", "neutral") in ("neutral","profitLoss","priceChange","growth"),
            "Use neutral, profitLoss, priceChange or growth for chart semantics")
    for key in ("roles","colors"):
        mapping = opts.get(key,{})
        require(isinstance(mapping,dict) and len(mapping)<=16 and all(label(k) and isinstance(v,str)
                and (v in ("benchmark","history","auxiliary") if key=="roles" else re.fullmatch("#[0-9a-fA-F]{6}",v))
                for k,v in mapping.items()), "Use roles by series (benchmark/history/auxiliary) or colors by series (#RRGGBB)")
    require(isinstance(opts.get("labels", False), bool),
            "options.labels must be true or false. Put a field-name map in section.labels in ReportSpec v2")
    require(opts.get("format", "number") in ("number", "fraction", "percent"),
            "Use number, fraction (0.15 → 15%) or percent (15 → 15%)")
    if "unit" in opts:
        require(label(opts["unit"]) and opts.get("format", "number") == "number", "Do not mix unit with percentage format")
    raw, source = resolve(spec.get("data"), kind, reader)
    if auto:
        kind = report_kind(raw, report_intent)
    cats, series = raw["categories"], raw["series"]
    require(isinstance(cats, list) and 1 <= len(cats) <= 2000, "Expected 1–2000 categories, no automatic sampling")
    if kind == "scatter":
        cats = [numeric(x) for x in cats]
    else:
        from datetime import date
        require(all(label(x) or isinstance(x, date) or type(x) in (int, float, Decimal) for x in cats),
                "Missing or invalid category")
        require(all(not isinstance(v, (float, Decimal)) or math.isfinite(v) for v in cats),
                "Non-finite category")
        cats = list(map(str, cats))
        require(all(c.strip().lower() not in ("undefined", "nan") for c in cats), "Invalid category label")
        if (len(set(cats)) != len(cats) and report_intent is not None and source.get("mode")=="table"
                and kind in ("bar","horizontal_bar") and not auto):
            # Disambiguate bars by the actual projected row, without selecting
            # extra fields or silently aggregating repeated observations.
            from collections import Counter
            counts = Counter(cats)
            cats = [f"{v} [#{i}]" if counts[v]>1 else v for i,v in enumerate(cats,1)]
            require(all(label(v) for v in cats), "Use shorter unique categories")
            source["categorySuffix"]="1-based projected row"
        require(len(set(cats)) == len(cats), "Duplicate categories. Choose an unambiguous x field")
    require(isinstance(series, list) and 1 <= len(series) <= 16 and len(series)*len(cats) <= 8000,
            "Use 1–16 series and at most 8000 values")
    if kind in SINGLE:
        require(len(series) == 1, "This chart needs exactly one series")
    if kind == "gauge":
        require(len(cats) == 1, "Gauge needs one value")
    if kind == "mixed":
        require(len(series) >= 2, "Mixed needs bars then lines")
    if kind == "radar":
        require(len(cats) >= 3, "Radar needs at least three axes")
    for key in ("min", "max"):
        if key in opts:
            require(kind in ("gauge", "radar"), "Only gauge and radar accept min/max")
            numeric(opts[key])
    names, values = [], []
    for item in series:
        require(isinstance(item, dict) and set(item) == {"name", "data"} and label(item["name"])
                and item["name"] not in names, "Use unique series names and data arrays")
        names.append(item["name"])
        row = item["data"]
        require(isinstance(row, list) and len(row) == len(cats), "Series length differs from categories")
        if kind in ("candlestick", "waterfall"):
            width = 4 if kind == "candlestick" else 2
            require(all(isinstance(v, list) and len(v) == width for v in row),
                    "Provide [open,close,low,high] or waterfall [start,end] per category")
            row = [list(map(numeric, v)) for v in row]
            if width == 4:
                require(all(lo <= min(a,b) <= max(a,b) <= hi for a,b,lo,hi in row), "Check low/high bounds")
            require(len(series) == 1, "Use one interval series")
        else:
            row = [numeric(v) if v is not None else None for v in row]
            observed = [v for v in row if v is not None]
            require(observed, "No numeric observations")
            if kind not in ("line", "bar", "area", "horizontal_bar", "mixed"):
                require(len(observed) == len(row), "Missing values cannot be displayed in this chart")
            if kind in ("pie", "donut", "treemap", "funnel"):
                require(min(row) >= 0 and max(row) > 0, "Expected nonnegative weights and a positive total")
            if kind in ("radar", "gauge"):
                require("min" in opts and "max" in opts and opts["min"] < opts["max"]
                        and opts["min"] <= min(row) <= max(row) <= opts["max"], "Set explicit min/max covering all values")
        values.append(row)
    return dict(kind=kind, categories=cats, names=names, values=values, title=title,
                options=opts, theme=theme, color=THEMES[theme]), source


class OutputConflict(ValueError):
    """An existing regular file contains a different artifact."""


def publish(folder, name, payload):
    Path(folder).mkdir(exist_ok=True)
    root = os.open(folder, os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        with TemporaryDirectory(dir=f"/proc/self/fd/{root}") as tmp:
            src = Path(tmp)/"artifact"
            src.write_bytes(payload)
            try:
                os.link(src, name, dst_dir_fd=root)
            except FileExistsError:
                if read_regular(root, name, 2097152) != payload:
                    raise OutputConflict("Output conflict. Choose another fileName")
    finally:
        os.close(root)
    return folder + "/" + name


def financial_script():
    from .report_spec import ASSETS
    return (ASSETS/"financial.js").read_text(encoding="utf-8")


def generate(spec):
    model, source = prepare(spec)
    payload = json.dumps(model, ensure_ascii=False, allow_nan=False, separators=(",", ":")).replace("<", "\\u003c")
    require(len(payload.encode()) <= 384000, "Chart data too large. Select a smaller scope")
    js = (VISUAL/"generate.js").read_text(encoding="utf-8") + "\n(" + payload + ");"
    if model["theme"] == "financial-light":
        js = (financial_script()+"\nconst model="+payload+";\n"+(VISUAL/"generate.js").read_text(encoding="utf-8")
              +"(model,'',createFinancialTheme([model]));")
    title = html.escape(model["title"] or model["names"][0])
    dark = model["theme"] == "dashboard-dark"
    page = f"""<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>{title}</title><style>body{{margin:0;background:{'#182433;color:#e6edf3' if dark else '#fff;color:#182433'};font:16px system-ui}}
main{{max-width:1200px;margin:auto;padding:clamp(12px,3vw,36px)}}h1{{font-size:clamp(18px,3vw,26px);overflow-wrap:anywhere}}
#chart{{height:clamp(330px,68vh,700px)}}output{{font-size:13px;opacity:.8}}</style>
<main><h1>{title}</h1><div id="chart"></div><output id="validation">正在绘制</output></main>
{charts.echarts_script()}<script>{js}</script>
<template id="echarts-license">{html.escape((VISUAL/"LICENSE.echarts").read_text(encoding="utf-8"))}</template></html>""".encode()
    require(len(page) <= 2097152, "Chart exceeds report size limit")
    sha = hashlib.sha256(page).hexdigest()
    stem = "chart-" + sha[:16]
    name = spec.get("fileName", stem + ".html")
    require(isinstance(name, str) and re.fullmatch(r"[\w-][\w. -]{0,100}\.html", name), "Use a simple .html filename")
    artifacts = dict(javascript=publish("work", stem+".js", js.encode()),
                     data=publish("work", stem+".json", payload.encode()))
    path = artifacts["html"] = publish("output", name, page)
    return dict(path=path, sha256=sha, source=source, bytes=len(page), artifacts=artifacts,
                chartTypes=[model["kind"]], charts=1, rows=len(model["categories"]),
                validation=dict(schema="passed", render="pending"), dependencies=["echarts"],
                browserSteps=[dict(action="chart", selector="#chart canvas"),
                              dict(action="text", selector="#validation", value="数据绑定已核对")])


if __name__ == "__main__":
    try:
        print(json.dumps(generate(json.load(sys.stdin)), ensure_ascii=False))
    except (ValueError, TypeError, OSError, AnalysisError, OverflowError) as exc:
        print(json.dumps(dict(error=str(exc)[:160] if type(exc) is ValueError else "Check authorized tableRef and output paths",
                              docs="runtime_python_analysis_search_docs", query="frontend_generate_chart")))
        sys.exit(1)
