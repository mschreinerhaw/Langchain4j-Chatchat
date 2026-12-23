"""Assemble an offline narrative and multiple bound charts in a single authorized call."""
import hashlib
import json
import os
import re
import sys
from html import escape

from . import AnalysisError, charts, read_table
from .dashboard import read_regular
from .frontend_chart import THEMES, VISUAL, label, prepare, publish, require


def prose(value):
    require(isinstance(value, str) and len(value) <= 5000, "Use plain text up to 5000 characters")
    return f"<p>{escape(value)}</p>" if value.strip() else ""


def revision(request):
    """Apply a bounded change to an immutable recipe. Never trust stored models or paths."""
    require(set(request) <= {"base", "changes", "fileName"}, "Send base, changes and optional new fileName")
    key, changes = request["base"], request.get("changes")
    require(isinstance(key, str) and re.fullmatch("[0-9a-f]{64}", key), "Invalid base revision")
    require(isinstance(changes, list) and 1 <= len(changes) <= 32, "Send 1–32 changes")
    directory = os.open("work", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    try:
        raw = read_regular(directory, "report-" + key + ".json", 1048576)
    finally:
        os.close(directory)
    require(hashlib.sha256(raw).hexdigest() == key, "Report recipe changed")
    spec = json.loads(raw)
    require(isinstance(spec, dict) and isinstance(spec.get("sections"), list), "Invalid base report")
    spec.pop("fileName", None)
    if "fileName" in request:
        spec["fileName"] = request["fileName"]
    for change in changes:
        require(isinstance(change, dict) and set(change) <= {"section", "chart", "set"}
                and isinstance(change.get("set"), dict) and change["set"], "Use section, optional chart and set")
        require("chart" not in change or "section" in change, "Select a section for this chart")
        target = spec
        for field, collection in (("section", "sections"), ("chart", "charts")):
            if field not in change:
                continue
            pos = change[field]
            items = target.get(collection)
            require(isinstance(items, list) and type(pos) is int and 1 <= pos <= len(items)
                    and isinstance(items[pos-1], dict), f"Invalid 1-based {field} position")
            target = items[pos-1]
        values = change["set"]
        if target is spec:
            require(set(values) <= {"title", "summary", "theme", "tableRef"}, "Select a section for this change")
        if "chart" in change:
            if "data" in values:
                for field in ("tableRef", "x", "y"):
                    target.pop(field, None)
            elif set(values) & {"tableRef", "x", "y"}:
                data = target.pop("data", None)
                if isinstance(data, dict) and "tableRef" in data:
                    target.update(data)
        target.update(values)
    return spec


def generate(spec):
    if isinstance(spec, dict) and "base" in spec:
        spec = revision(spec)
    require(isinstance(spec, dict) and not set(spec)-{"title","summary","sections","theme","tableRef","fileName"},
            "Use title, summary, sections, theme, tableRef and fileName")
    sections, theme = spec.get("sections"), spec.get("theme", "enterprise-blue")
    require(label(spec.get("title")) and theme in THEMES, "Provide a title and supported theme")
    require(isinstance(sections,list) and 1 <= len(sections) <= 20, "Provide 1–20 sections")
    recipe = json.dumps(spec, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":")).encode()
    require(len(recipe) <= 1048576, "Report specification too large")
    key = hashlib.sha256(recipe).hexdigest()
    models, blocks, links, checks, bindings = [], [], [], [], []
    frames = {}

    def read(ref):
        require(isinstance(ref, str) and ref.strip(), "Provide a resultTable as tableRef or inline data")
        # One immutable read per small source for this call. Never cache across tasks.
        if ref in frames:
            return frames[ref]
        frame = read_table(ref)
        if frame.height <= 2000 and frame.estimated_size() <= 2**20 and len(frames) < 12:
            frames[ref] = frame
        return frame

    for pos, section in enumerate(sections, 1):
        require(isinstance(section,dict) and not set(section)-{"title","conclusion","charts","tableRef"}
                and label(section.get("title")), f"Check section {pos} title and keys")
        heading = escape(section["title"])
        links.append(f'<a href="#s{pos}">{pos:02} · {heading}</a>')
        figures = []
        items = section.get("charts", [])
        require(isinstance(items,list) and len(models)+len(items)<=12, "Use up to 12 charts per report")
        require(items or (isinstance(section.get("conclusion"),str) and section["conclusion"].strip()),
                f"Empty section {pos}")
        for j, item in enumerate(items,1):
            require(isinstance(item,dict) and not set(item)-{"chartType","title","x","y","tableRef","options","data"},
                    f"Check section {pos} chart {j} keys")
            chart = dict(item,theme=theme)
            if "data" in chart:
                require(not set(chart) & {"x", "y", "tableRef"}, f"Section {pos} chart {j}: choose data or field bindings")
            else:
                ref = chart.pop("tableRef",section.get("tableRef",spec.get("tableRef")))
                chart["data"] = dict(tableRef=ref,x=chart.pop("x",None),y=chart.pop("y",None))
            try:
                model, source = prepare(chart,reader=read)
            except AnalysisError as exc:
                raise ValueError(f"Section {pos} chart {j}: verify tableRef in analysis_catalog and source snapshot") from exc
            except ValueError as exc:
                raise ValueError(f"Section {pos} chart {j}: {exc}") from exc
            i = len(models)
            models.append(model)
            bindings.append(source)
            name = escape(model["title"] or " / ".join(model["names"]))
            figures.append(f'<figure><figcaption>{name}</figcaption><div class="plot" id="chart-{i}"></div>'
                           f'<footer><output id="validation-{i}">正在绘制</output> · {len(model["categories"])} 个观测</footer>'
                           f'<details><summary>查看原始数值</summary><div class="scroll" id="rows-{i}"></div></details></figure>')
            checks.extend([dict(action="chart",selector=f"#chart-{i} canvas"),
                           dict(action="text",selector=f"#validation-{i}",value="数据绑定已核对")])
        blocks.append(f'<section id="s{pos}"><h2><span>{pos:02}</span> {heading}</h2>'
                      + prose(section.get("conclusion","")) + '<div class="grid">' + "".join(figures) + '</div></section>')
    require(models, "Include at least one chart")
    payload = json.dumps(models, ensure_ascii=False, allow_nan=False, separators=(",",":")).replace("<","\\u003c")
    require(len(payload.encode()) <= 512000, "Excess chart data. Select a smaller scope explicitly")
    renderer = (VISUAL/"generate.js").read_text(encoding="utf-8")
    title = escape(spec["title"])
    css = (VISUAL/"multi-report.css").read_text(encoding="utf-8")
    license_text = escape((VISUAL/"LICENSE.echarts").read_text(encoding="utf-8"))
    page = f"""<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>{title}</title><style>{css}</style><body class="{theme}" style="--accent:{THEMES[theme]}">
<main><header><h1>{title}</h1>{prose(spec.get("summary",""))}</header>
<nav aria-label="章节">{"".join(links)}</nav>{"".join(blocks)}</main>
{charts.echarts_script()}<script type="application/json" id="models">{payload}</script>
<script>const draw={renderer};
JSON.parse(document.getElementById("models").textContent).forEach((model,i)=>{{
  draw(model,"-"+i);
  const target=document.getElementById("rows-"+i);
  target.parentNode.addEventListener("toggle",()=>{{
    if(!target.parentNode.open || target.firstChild)return;
    const table=document.createElement("table");
    function row(values){{const tr=table.insertRow();for(const v of values)tr.insertCell().textContent=v??"—"}}
    row(["分类",...model.names]);
    model.categories.forEach((x,k)=>row([x,...model.values.map(v=>v[k])]));
    target.append(table);
  }});
}});</script><template id="echarts-license">{license_text}</template></body></html>""".encode()
    require(len(page)<=2097152, "Report too large. Reduce text or chart data")
    digest = hashlib.sha256(page).hexdigest()
    name = spec.get("fileName",f"report-{digest[:16]}.html")
    require(isinstance(name,str) and re.fullmatch(r"[\w-][\w. -]{0,100}\.html", name),"Use a simple .html filename")
    index = json.dumps(bindings,ensure_ascii=False,sort_keys=True).encode()
    manifest = publish("work","bindings-"+hashlib.sha256(index).hexdigest()[:20]+".json",index)
    publish("work", "report-" + key + ".json", recipe)
    path = publish("output",name,page)
    return dict(revision=key,path=path,sha256=digest,bytes=len(page),charts=len(models),sections=len(sections),
                chartTypes=[m["kind"] for m in models],source=dict(mode="report",bindingsFile=manifest),
                validation=dict(schema="passed",render="pending"),browserSteps=checks)


if __name__ == "__main__":
    try:
        print(json.dumps(generate(json.load(sys.stdin)),ensure_ascii=False))
    except (ValueError, TypeError, OSError, AnalysisError, OverflowError) as exc:
        print(json.dumps(dict(error=str(exc)[:180] if type(exc) is ValueError else "Check field mappings, references and paths",
                              query="frontend_generate_report")))
        sys.exit(1)
