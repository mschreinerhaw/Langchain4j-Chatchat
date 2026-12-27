"""ReportSpec v2. Render only explicit projections of verified task-local results."""
import json
import math
import re
from pathlib import Path
from datetime import date
from decimal import Decimal
from .frontend_chart import bound_number, require

COMPONENTS = ("text","narrative","auto","chart","table","kpi","reconcile","risk","ranking","returns","benchmark","dashboard","ledger")

ASSETS = Path("/opt/chatchat/report-spec")
if not ASSETS.is_dir():
    ASSETS = next((p/"frontend-resource-hub/report-assets/spec2" for p in Path(__file__).parents
                   if (p/"frontend-resource-hub/report-assets/spec2").is_dir()), ASSETS)


def bundle():
    """Measure actual local assets, independent of service version or deployment tag."""
    from hashlib import sha256
    manifest = json.loads((ASSETS/"manifest.json").read_text("utf8"))
    files = {name:sha256((ASSETS/name).read_bytes()).hexdigest() for name in
             ("components.json","financial.js","layout.json","report.css","report.js")}
    version = "2-" + sha256(json.dumps(files,separators=(",",":")).encode()).hexdigest()[:16]
    require(manifest == dict(protocol=2,resourceVersion=version,files=files),
            "ReportSpec asset mismatch. Redeploy the matching Hub and Worker assets")
    return manifest


def mode():
    return (ASSETS/"mode").read_text().strip() if (ASSETS/"mode").exists() else "legacy"


def scalar(x):
    if x is None or isinstance(x, (bool, str)):
        return x
    if isinstance(x, date):
        return x.isoformat()
    if isinstance(x, (int, float, Decimal)):
        require(math.isfinite(x), "Handle non-finite values in SQL")
        if abs(x) > 9007199254740991 or isinstance(x, Decimal) and Decimal(str(float(x))) != x:
            return str(x)
        return float(x) if isinstance(x, Decimal) else x
    raise ValueError("Project scalar fields in SQL before rendering")


def encode(value):
    return json.dumps(value, ensure_ascii=False, allow_nan=False, separators=(",", ":")).replace("<", "\\u003c")


def mixed_annotations(labels):
    # Treat short trailing annotations as a reason to review the axis,
    # never as authority to convert values or infer a business unit.
    annotations = [re.search(r"[(（\[]([^()（）\[\]\d\s]{1,12})[)）\]]\s*$",str(x)) for x in labels]
    tags = {m[1] for m in annotations if m}
    return len(tags)>1 or bool(tags) and any(not m for m in annotations)


def placeholder(name):
    return bool(re.fullmatch(r"(?:v|c|f|m|col(?:umn)?|field|value|metric|expr)[_-]?[0-9]+", name, re.I))


class PreflightError(ValueError):
    def __init__(self, issues, binding_issues=()):
        self.binding_issues = binding_issues
        self.issues = issues
        super().__init__(" | ".join(issues))


STAT_PATTERN = r"\{\{stat:(first|last|countmin|countmax|min|max|sum|delta|min2|max2|argmin2?|argmax2?):([^:{}]{1,128})(?::([^:{}]{1,128}))?\}\}"


def preflight(spec, read, repairs):
    """Check independent bindings before rendering. Never select a table by recency."""
    from . import AnalysisError
    from .frontend_chart import TYPES, REPORT_INTENTS, THEMES, label
    sections = spec["sections"]
    issues = []
    binding_issues = []

    def add(message):
        message = message[:240]
        if message not in issues:
            issues.append(message)

    def valid(ref):
        return isinstance(ref, str) and re.fullmatch(r"r_[a-f0-9]{20}", ref)

    if not label(spec.get("title")) or spec.get("theme","financial-light") not in tuple(THEMES):
        add("Provide a title and supported theme")
    if spec.get("layout","auto") not in ("auto","single","paired"):
        add("layout: auto, single or paired")
    if spec.get("scene","analysis") not in ("analysis","briefing","reconciliation"):
        add("Check scene")
    refs = []
    for s in sections:
        if not isinstance(s,dict):
            continue
        if "tableRef" in s:
            refs.append(s["tableRef"])
        if isinstance(s.get("charts"), list):
            for chart in s["charts"]:
                if isinstance(chart, dict) and "tableRef" in chart:
                    refs.append(chart["tableRef"])
    metrics = spec.get("metrics", {})
    if isinstance(metrics, dict):
        refs.extend(m["tableRef"] for m in metrics.values() if isinstance(m, dict) and "tableRef" in m)
    root = spec.get("tableRef")
    local = re.compile(r"\{\{(?:cell:\d+:|stat:)")
    if ("tableRef" not in spec and refs and all(valid(r) and r == refs[0] for r in refs)
            and any(local.search(str(spec.get(k, ""))) for k in ("summary", "sourceNote"))
            and all("tableRef" in s or not set(s) & {"fields","columns","x","y","charts","component"}
                    for s in sections)
            and (not metrics or isinstance(metrics, dict) and all(
                isinstance(m, dict) and "tableRef" in m for m in metrics.values()))):
        root = spec["tableRef"] = refs[0]
        repairs.append(dict(action="bind unique report table", tableRef=root))

    from . import tables
    literal_tables = {name for name, entry in tables._results().items() if entry.get("constantRows")}
    failed = set()
    def source(ref, path):
        if isinstance(ref,str) and ref in literal_tables:
            add(f"{path}: {ref} contains only SQL constants, not calculated evidence. Use component text or risk with conclusion and no tableRef for commentary.")
            return
        if not valid(ref):
            add(f"{path}: use a registered resultTable as tableRef")
            return
        if ref in failed:
            return
        try:
            return read("result:" + ref)
        except (AnalysisError, ValueError, OSError, KeyError):
            failed.add(ref)
            add(f"{path}: check registered result {ref} and its source snapshot")

    # Resolve named summary statistics only if exactly one declared source
    # contains every referenced field. Never guess by position or recency.
    if ("tableRef" not in spec and refs and all(map(valid, refs)) and len(set(refs)) > 1
            and all("tableRef" in s for s in sections) and not metrics):
        text = "\n".join(str(spec.get(k, "")) for k in ("summary", "sourceNote"))
        names = re.findall(r"\{\{stat:[a-z0-9]+:([^:{}]{1,128})\}\}", text)
        if names and len(names) == len(local.findall(text)) and not any(n.isdigit() for n in names):
            candidates = []
            for ref in dict.fromkeys(refs):
                frame = source(ref, "summary")
                if frame is not None and set(names).issubset(frame.columns):
                    candidates.append(ref)
            if len(candidates) == 1 and not failed:
                root = spec["tableRef"] = candidates[0]
                repairs.append(dict(action="bind unique statistic source", tableRef=root))
            else:
                add("Set report tableRef for summary statistics. Matching sources: " +
                    (", ".join(candidates) or "none"))

    def check_text(text, ref, path):
        if not isinstance(text, str) or len(text)>5000:
            add(f"{path}: expected plain text up to 5000 characters")
            return
        if local.search(text) and not valid(ref):
            add(f"{path}: Set tableRef on the section or report for local numeric bindings")
        for name in re.findall(r"\{\{metric:([\w-]+)\}\}", text):
            if not isinstance(metrics,dict) or name not in metrics:
                add(f"{path}: Unknown metric {name}")
                if len(binding_issues) < 12:
                    binding_issues.append(dict(code="REPORT_METRIC_UNDEFINED", location=path, metric=name[:96],
                        declared=list(metrics)[:16] if isinstance(metrics, dict) else [],
                        action="Use a declared metric with verified inputs or disclose the missing definition. Never invent a value."))
        if "{{stat:" in text:
            frame = source(ref, path) if valid(ref) else None
            if "{{stat:" in re.sub(STAT_PATTERN, "", text):
                add(path+": unsupported statistic. Use {{stat:min:2}} or {{stat:argmin:2:1}} for labels. Bind other operations to an SQL result cell.")
            for match in re.finditer(STAT_PATTERN,text):
                op, field, dimension = match.groups()
                if (dimension is not None) != op.startswith("arg"):
                    add(path+": Use {{stat:argmax:2:1}} for labels at a maximum or {{stat:max:2}} for the value")
                for key in (field,dimension):
                    if frame is None or key is None:
                        continue
                    ok = (len(key)<=4 and 1<=int(key)<=frame.width) if key.isascii() and key.isdigit() else key in frame.columns
                    if not ok:
                        if len(binding_issues) < 12:
                            binding_issues.append(dict(code="REPORT_FIELD_MISSING", location=path, tableRef=ref,
                                field=key, available=[c[:96] for c in frame.columns[:24]], fieldCount=frame.width,
                                action="Check the selected result and grain. Use an existing field or an explicit cell from the correct result."))
                        add(f"{path}: statistic {op} field {key} missing from {ref}. Use an exact field or 1-based column. Bind cross-table values with explicit cell refs.")
        for m in re.finditer(r"\{\{cell:(?:(r_[a-f0-9]{20}):)?(\d{1,4}):([^:{}]{1,128})\}\}", text):
            name, row, field = m.groups()
            if not name and not valid(ref):
                continue
            frame = source(name or ref, path)
            if frame is None:
                continue
            if not 1 <= int(row) <= frame.height:
                token = "{{cell:" + (name or ref) + ":" + row + ":" + field + "}}"
                add(f"Cell outside registered result: {token} in {path}. {frame.height} SQL rows (1-based). Display totals are not SQL rows.")
            if field.isascii() and field.isdigit():
                if not 1 <= int(field) <= frame.width:
                    add(f"{path}: Invalid 1-based column {field}")
            elif field not in frame.columns:
                add(f"{path}: check result field {field}")

    if "fileName" in spec and not (isinstance(spec["fileName"], str) and
            re.fullmatch(r"[\w-][\w. -]{0,100}\.html", spec["fileName"])):
        add("Use a simple .html filename")
    if isinstance(metrics, dict):
        for key, metric in list(metrics.items())[:48]:
            if not isinstance(metric,dict):
                add(f"Metric {key}: expected a field binding")
                continue
            frame = source(metric.get("tableRef",root), f"Metric {key}")
            if frame is not None and metric.get("field") not in frame.columns:
                add(f"Metric {key}: use an exact field")
            for where in ("where","minusWhere"):
                if where in metric and not isinstance(metric[where],dict):
                    add(f"Metric {key}.{where}: use exact key/value filters")
    for key in ("summary","sourceNote"):
        check_text(spec.get(key,""), root, key)
    for pos, s in enumerate(sections, 1):
        path = f"Section {pos}"
        if not isinstance(s,dict):
            add(f"{path}: expected a section object")
            continue
        allowed = {"title","conclusion","component","span","link","labels","fields","units","groups","detail",
                   "compare","totals","charts","tableRef","chartType","x","y","intent","row","columns","options","unitField"}
        unknown = set(s)-allowed
        if unknown:
            add(f"{path}: unknown keys {str(sorted(unknown))[:100]}. Use conclusion for prose; no SQL needed.")
        if s.get("component") in ("text","narrative","risk") and not set(s) & {"charts","fields","x","y","columns","rows"}:
            if not isinstance(s.get("conclusion"),str) or not s["conclusion"].strip():
                add(f"{path}: supply conclusion text or structured risk items")
        if s.get("component") in ("text","narrative") and set(s) & {"charts","fields","x","y","columns"}:
            add(f"{path}: text uses conclusion only. Use a data component for projections.")
        if not label(s.get("title")):
            add(f"{path}: provide a title")
        ref = s.get("tableRef", root)
        axis = s.get("x")
        text = s.get("conclusion")
        frame = source(ref,path) if isinstance(axis,str) and ":label}}" in str(text) else None
        if (frame is not None and isinstance(text,str) and axis in frame.columns
                and "label" not in frame.columns and "charts" not in s and not re.search(r"[:{}]",axis)):
            def bind_axis(m):
                return m[1]+axis+"}}"
            bound,n = re.subn(r"(\{\{stat:arg(?:min|max)2?:[^:{}]{1,128}:)label\}\}",bind_axis,text)
            if n:
                s["conclusion"]=bound
                repairs.append(dict(section=pos,action="bind statistic label to explicit x",field=axis))
        check_text(s.get("conclusion",""), ref, path)
        if s.get("intent","auto") not in tuple(REPORT_INTENTS):
            add(f"{path}: check intent")
        if s.get("chartType","auto") not in ("auto", *TYPES):
            add(f"{path}: check chartType")
        if s.get("span","auto") not in ("half","full","auto"):
            add(f"{path}: use span half or full")
        if s.get("component","auto") not in COMPONENTS:
            add(f"{path}: unknown component")
        kind = s.get("component")
        if kind in ("table","kpi","reconcile","returns","ledger","dashboard","benchmark"):
            if ref is None:
                add(f"{path}: use a registered resultTable as tableRef")
            if kind in ("ledger","dashboard") and not s.get("fields"):
                add(f"{path}: use fields for {kind}")
            elif kind=="benchmark":
                if "x" not in s or not isinstance(s.get("y"), list) or len(s["y"])!=2:
                    add(f"{path}: benchmark requires x and y=[primary,reference] field names")
            elif not any(s.get(k) for k in ("fields","columns","y","charts","labels","compare","detail")):
                add(f"{path} ({kind}): set fields to the exact result column names to display")
        if "options" in s and not isinstance(s["options"],dict):
            add(f"{path}: options must be an object")
        if "charts" in s and not isinstance(s["charts"], list):
            add(f"{path}: charts must be an array")
        for key in ("fields","columns","y","totals","compare","detail"):
            if key in s and not isinstance(s[key],list):
                add(f"{path}.{key}: expected array")
        for j, chart in enumerate(s.get("charts", []) if isinstance(s.get("charts"), list) else [], 1):
            location = f"{path} chart {j}"
            if not isinstance(chart,dict):
                add(f"{location}: expected a chart object")
                continue
            bad = set(chart)-{"chartType","title","x","y","tableRef","options","data","columns","row","intent"}
            if bad:
                add(f"Check section {pos} chart {j} keys: {str(sorted(bad))[:100]}")
            if "options" in chart and not isinstance(chart["options"],dict):
                add(f"{location}: options must be an object")
            if chart.get("chartType","auto") not in ("auto", *TYPES):
                add(f"{location}: check chartType")
            if chart.get("intent","auto") not in tuple(REPORT_INTENTS):
                add(f"{location}: check intent")
            chart_ref = chart.get("tableRef", ref)
            if "data" not in chart and (chart_ref is not None or set(chart) & {"x","y","columns"}):
                frame = source(chart_ref, location)
                for key in ("x","y","columns"):
                    if key not in chart:
                        continue
                    selected = [chart[key]] if key=="x" else chart[key]
                    if not isinstance(selected,list):
                        add(f"{location}.{key}: expected array")
                    elif frame is not None:
                        for value in selected:
                            if not ((type(value) is int and 1<=value<=frame.width)
                                    or isinstance(value,str) and value in frame.columns):
                                add(f"{location}.{key}: check result field {str(value)[:64]}")
        if "tableRef" in s and not set(s) & {"x","y","fields","columns","row","compare","totals","detail"}:
            source(ref, path)
        if not set(s) & {"x","y","fields","columns","row","compare","totals","detail"}:
            continue
        frame = source(ref, path)
        if frame is None:
            continue
        for key in ("labels", "groups", "units"):
            mapping = s.get(key,{})
            if not isinstance(mapping,dict):
                add(f"{path}: provide a {key} field map")
            else:
                for name, text in mapping.items():
                    if name not in frame.columns or not isinstance(text,str) or len(text)>60 or (key=="labels" and not text.strip()):
                        add(f"{path}: check {key} for field {str(name)[:64]}")
        if "row" in s and not (type(s["row"]) is int and 1 <= s["row"] <= frame.height):
            add(f"{path}: Check selected row (1–{frame.height})")
        for key in ("x","y","fields","columns","totals","compare","detail"):
            if key not in s:
                continue
            values = [s[key]] if key=="x" else s[key]
            if not isinstance(values,list):
                add(f"{path}.{key}: expected array")
                continue
            for v in values[:32]:
                if not ((type(v) is int and 1<=v<=frame.width) or isinstance(v,str) and v in frame.columns):
                    add(f"{path}.{key}: check result field {str(v)[:64]}")
    if issues:
        raise PreflightError(issues, binding_issues)


def field_catalog():
    """Read display metadata only. Never open a table or change evidence from a catalog entry."""
    import os
    import hashlib
    from .dashboard import read_regular

    def unique(pairs):
        obj = dict(pairs)
        if len(obj) != len(pairs):
            raise ValueError("duplicate key")
        return obj

    raw = None
    try:
        directory = os.open("work", os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        try:
            raw = read_regular(directory, "catalog.json", 131072)
        finally:
            os.close(directory)
        digest = hashlib.sha256(raw).hexdigest()
        data = json.loads(raw.decode("utf-8-sig"), object_pairs_hook=unique)
        if not isinstance(data,dict) or type(data.get("version")) is not int or data["version"] != 1 or not isinstance(data.get("tables"),dict):
            raise ValueError("invalid catalog")
        return data["tables"], digest
    except FileNotFoundError:
        return {}, None
    except (OSError, ValueError, RecursionError):
        return {}, "invalid"


def share_labels(plan, sections, catalog=None):
    """Reuse only unambiguous captions on the same projected result, never the data."""
    captions, formats = {}, {}
    for view, section in zip(plan["sections"], sections):
        opts = section.get("options") or {}
        for field in view.get("fields", []):
            key = (view["ref"], field)
            unit = view.get("units", {}).get(field)
            if isinstance(section.get("y"), list) and field in section["y"] and isinstance(opts, dict):
                unit = unit or opts.get("unit")
                if opts.get("format") in ("fraction", "percent"):
                    formats.setdefault(key, set()).add(opts["format"])
            if unit:
                formats.setdefault(key, set()).add(str(unit))
            text = view.get("labels", {}).get(field)
            if text:
                captions.setdefault(key, set()).add(text)
                suffix = re.search(r"[（(]([^()（）]+)[)）]$", text)
                if suffix:
                    formats.setdefault(key, set()).add(suffix[1])
    for pos, view in enumerate(plan["sections"], 1):
        fields = view.get("fields", [])
        names = view.get("labels", {})
        inherited = {}
        for field in fields:
            key = (view["ref"], field)
            choices = captions.get(key, set())
            if field not in names and len(choices)==1 and len(formats.get(key, ())) <= 1:
                inherited[field] = next(iter(choices))
        merged = {**names, **inherited}
        if inherited and len({merged.get(k,k) for k in fields}) == len(fields):
            view["labels"] = merged
            plan["repairs"].append(dict(section=pos, action="reuse same-result labels", fields=list(inherited)))
        # A catalog cannot override an explicit or unambiguously inherited caption.
        entry = (catalog or {}).get(view.get("ref"))
        if isinstance(entry, dict) and isinstance(entry.get("fields"), dict):
            names = view.setdefault("labels", {})
            applied = []
            for k in fields:
                caption = entry["fields"].get(k)
                if k in names or not isinstance(caption,str) or not 0 < len(caption.strip()) <= 60:
                    continue
                caption = caption.strip()
                if (not caption.isprintable() or "{" in caption or "}" in caption
                        or any(names.get(other,other)==caption for other in fields if other!=k)):
                    continue
                names[k] = caption
                applied.append(k)
            if applied:
                plan["repairs"].append(dict(section=pos, action="apply catalog labels", fields=applied))
        missing = [k for k in fields if placeholder(view.get("labels", {}).get(k,k))]
        if missing:
            plan.setdefault("missingLabels", []).append(dict(section=pos, fields=missing))


def normalize(spec, read, bindings, catalog=None):
    tier = mode()
    version = spec.get("version", 1)
    require(type(version) is int and version in (1, 2), "Use version 1 or 2")
    if version == 1:
        return None, {k:v for k,v in spec.items() if k != "version"}
    if tier == "legacy":
        tier = "quality"
    layout = spec.get("layout", "auto")
    require(layout in ("auto","single","paired"), "layout: auto, single or paired")
    scene = spec.get("scene","analysis")
    require(scene in ("analysis","briefing","reconciliation"), "Check scene")
    plan = dict(version=2, resourceVersion=bundle()["resourceVersion"], tier=tier, layout=layout, scene=scene, sections=[], repairs=[])
    clean = {k:v for k,v in spec.items() if k not in ("version","layout","scene")}
    clean["sections"] = []
    require(isinstance(spec.get("sections"),list) and 1 <= len(spec["sections"]) <= 20, "Supply 1–20 sections")
    for pos, original in enumerate(spec["sections"], 1):
        require(isinstance(original,dict), "Each section must be an object")
        s = dict(original)
        if s.get("charts")==[] and any(k in s for k in ("x","y","columns")):
            s.pop("charts")
        view = {k:s.pop(k) for k in ("component","fields","labels","units","groups","totals","compare","span","link","detail") if k in s}
        kind = view.get("component","auto")
        require(kind in COMPONENTS, "Unknown component")
        require(view.get("span","auto") in ("half","full","auto"), "Use span half or full")
        require(isinstance(view.get("link",""), str), "Use link to identify a shared key domain")
        ref = s.get("tableRef",spec.get("tableRef"))
        view.update(kind=kind)
        plan["sections"].append(view)
        clean["sections"].append(s)
        if kind in ("text","narrative") or (kind=="risk" and not set(original) & {"fields","columns","x","y","charts","tableRef"}):
            continue
        if kind in ("benchmark","dashboard","ledger"):
            require(ref and not set(s) & {"charts","columns","unitField"},
                    f"Section {pos}: {kind} needs a resultTable and a single projection")
            if kind == "benchmark":
                ys = s.get("y")
                require("x" in s and isinstance(ys,list) and len(ys)==2 and all(isinstance(y,str) for y in ys)
                        and ys[0]!=ys[1] and "fields" not in view,
                        f"Section {pos}: benchmark requires x and y=[primary,reference] field names")
            else:
                require(view.get("fields") and not set(s) & {"x","y"},
                        f"Section {pos}: use fields for {kind}")
        if not ref or not (view.keys()-{"span","link","kind"} or kind not in ("auto","risk") or
                           set(s)&{"x","y","columns","intent","tableRef"}):
            continue
        require(isinstance(ref,str) and re.fullmatch("r_[a-f0-9]{20}",ref), "Use a registered resultTable")
        frame = read("result:"+ref)
        require(0 <= frame.height <= 2000, "Aggregate or page the authorized result to at most 2000 rows")
        def field(f):
            if type(f) is int and 1 <= f <= frame.width:
                return frame.columns[f-1]
            require(isinstance(f,str) and f in frame.columns, f"Section {pos}: check result field {str(f)[:80]}")
            return f
        fields = view.get("fields")
        if fields is None:
            if "columns" in s:
                fields = s["columns"]
            elif "x" in s and isinstance(s.get("y"), list):
                fields = [s["x"], *s["y"]]
                if "unitField" in s:
                    fields.append(s["unitField"])
            elif "charts" in s:
                continue
            else:
                if kind in ("auto","chart","risk","ranking"):
                    continue
                # Only project explicitly named columns. Never expand to the whole table.
                labels = view.get("labels", {})
                compare = view.get("compare", [])
                detail = view.get("detail", [])
                require(isinstance(labels, dict) and isinstance(compare, list) and isinstance(detail, list)
                        and all(isinstance(k, str) for k in compare + detail),
                        f"Section {pos}: supply a labels map and field names in compare/detail")
                fields = list(dict.fromkeys([*labels, *compare, *detail]))
                require(fields, f"Section {pos} ({kind}): set fields to the exact result column names to display")
                plan["repairs"].append(dict(section=pos, action="project named labels, compare and detail fields"))
        require(isinstance(fields,list) and 1 <= len(fields) <= 32, "Choose 1–32 fields")
        fields = list(map(field,fields))
        require(len(set(fields))==len(fields), "Choose distinct fields")
        for key in ("groups","units"):
            mapping = view.get(key,{})
            require(isinstance(mapping,dict) and all(k in fields and isinstance(v,str) and len(v)<=60
                    for k,v in mapping.items()), f"Map {key} by selected field")
        # options.labels toggles chart annotations. A field map belongs to the section.
        if isinstance(s.get("options"), dict) and isinstance(s["options"].get("labels"), dict):
            opts = s["options"].copy()
            nested = opts.pop("labels")
            require("labels" not in view or view["labels"] == nested,
                    f"Section {pos}: conflicting labels. Keep the field map at section level")
            view["labels"] = nested
            s["options"] = opts
            plan["repairs"].append(dict(section=pos, action="options.labels field map -> section labels"))
        labels = view.get("labels", {})
        if isinstance(labels, dict) and set(labels).intersection(fields):
            extra = set(labels).difference(fields)
            if extra and extra.issubset(frame.columns):
                labels = {k:v for k,v in labels.items() if k in fields}
                plan["repairs"].append(dict(section=pos, action="ignore unselected labels", count=len(extra)))
        require(isinstance(labels, dict) and all(
            k in fields and isinstance(v, str) and v.strip() and len(v) <= 60
            for k, v in labels.items()), f"Section {pos}: map labels from selected fields to readable names")
        labels = {k: v.strip() for k, v in labels.items()}
        require(len({labels.get(k, k) for k in fields}) == len(fields),
                f"Section {pos}: use distinct display labels")
        if labels:
            view["labels"] = labels
        row = s.get("row")
        if row is not None:
            require(type(row) is int and 1 <= row <= frame.height, "Check selected row")
        if row is not None:
            view["row"] = row
        selected = frame.select(fields)
        if row is not None:
            selected = selected.slice(row-1,1)
        require(selected.estimated_size() <= 1024*1024, "Reduce selected fields or rows")
        numeric = [k for k in fields if frame.schema[k].is_numeric()]
        roles = [item for group in (s.get("columns"), s.get("y"), view.get("totals"), view.get("compare"))
                 if isinstance(group, list) for item in group if isinstance(item, str)]
        if roles:
            for k in fields:
                if k not in roles or k in numeric:
                    continue
                observed = selected[k].drop_nulls()
                if len(observed) and all(isinstance(bound_number(v), Decimal) for v in observed):
                    require(all(type(scalar(bound_number(v))) in (int,float) for v in observed),
                            f"Section {pos}, field {k}: choose explicit SQL display precision before numeric rendering")
                    numeric.append(k)
                    plan["repairs"].append(dict(section=pos, action="bind decimal text", field=k))
        numeric = [k for k in fields if k in numeric]
        for key in ("totals","compare","detail"):
            cols = view.get(key,[])
            require(isinstance(cols,list) and all(isinstance(k,str) and k in (fields if key=="detail" else numeric)
                    for k in cols), f"Check {key} against selected columns")
        require(len(view.get("compare",[])) in (0,2), "compare requires actual and reference")
        rows = [[scalar(bound_number(v) if k in numeric else v) for k, v in zip(fields, record)]
                for record in selected.iter_rows()]
        view.update(ref=ref, fields=fields, numeric=numeric, rows=rows)
        bindings.append(dict(mode="table",tableRef="result:"+ref,columns=fields,row=row,section=pos))
        units = view.get("units",{})
        opts = s.get("options") or {}
        require(isinstance(opts,dict), "options must be an object")
        if kind == "benchmark":
            a,b = s["y"]
            require(a in numeric and b in numeric and units.get(a)==units.get(b)
                    and (units.get(a) or opts.get("unit") or opts.get("format") in ("percent","fraction")),
                    f"Section {pos}: declare one common unit for both benchmark series")
            require(isinstance(opts.get("roles",{}),dict), "Use a series role map")
            opts = dict(opts, roles={b:"benchmark", **opts.get("roles",{})})
            if units.get(a) and not opts.get("format"):
                opts.setdefault("unit",units[a])
            s["options"]=opts
            if len(rows)==1 and s.get("chartType") in (None,"auto"):
                s.update(intent="comparison",chartType="bar")
                plan["repairs"].append(dict(section=pos,action="single period benchmark: compare bars"))
            else:
                s.setdefault("intent","trend")
                if s.get("chartType") in (None,"auto"):
                    s["chartType"]="line"
        if kind == "dashboard":
            require(len(fields)>1 and len(rows)>=1 and all(k in numeric for k in fields[1:])
                    and all(r[0] is not None and all(type(v) in (int,float) for v in r[1:]) for r in rows)
                    and len({str(r[0]) for r in rows})==len(rows),
                    f"Section {pos}: use distinct ordered periods and complete numeric series, or use table")
        if view.get("compare"):
            a,b = view["compare"]
            require(a != b, f"Section {pos}: compare needs distinct fields for actual and reference. "
                    "Omit compare for a summary table. Comparing a column to itself proves nothing.")
            claim = s.get("conclusion","")
            if re.search(r"(?:^|[，。；,;：:\s])(?:无差异|(?:全部|各项|所有)?(?:差异|差额)(?:均)?[为是=＝]\s*0(?:\.0+)?(?![0-9]|[.,][0-9])(?:元)?|no differences?)(?=$|[，。；,;.！!\s])", claim, re.I):
                i,j = fields.index(a), fields.index(b)
                invalid = next((n for n, row in enumerate(rows,1)
                                if type(row[i]) not in (int,float) or type(row[j]) not in (int,float)
                                or row[i] != row[j]), None)
                require(rows and invalid is None,
                        f"Section {pos}: zero difference is not supported for compare [{a}, {b}] "
                        f"at displayed row {invalid or 1}. Choose the matching reference field, "
                        "remove compare for a summary or qualify the conclusion.")
            require(not units.get(a) or not units.get(b) or units[a]==units[b], "Compare fields with equivalent units")
        # A slash in a unit may mean a rate. Split only when every label
        # explicitly declares a suffix and all declared alternatives occur.
        if len(fields)==2 and numeric==fields[1:] and rows:
            unit = units.get(fields[1],"")
            parts = {part.strip() for part in re.split(r"[/／|]",unit) if part.strip()}
            if len(parts)>1:
                tags = [next((u for u in sorted(parts,key=len,reverse=True)
                        if str(row[0]).endswith(("_"+u,"("+u+")","（"+u+"）","["+u+"]"))),None)
                        for row in rows]
                if set(tags)==parts:
                    require(not view.get("totals"), "Aggregate by unit before requesting totals")
                    view["rowUnits"]=tags
                    plan["repairs"].append(dict(section=pos,action="distinct row units; avoid shared scale"))
        choice = kind
        if kind == "dashboard" and len(rows)==1:
            choice="kpi"
            plan["repairs"].append(dict(section=pos,action="single period dashboard: show snapshot without trend"))
        if kind == "auto" and tier in ("smart","quality") and s.get("chartType") in (None,"auto"):
            magnitudes = [abs(v) for row_values in rows for v in row_values
                          if type(v) in (float,int) and v]
            # Preserve every selected observation without guessing keys or exposing other columns.
            axis = field(s["x"]) if ("x" in s and "y" in s and "charts" not in s
                     and "unitField" not in s and s.get("intent")!="relationship") else None
            if axis in fields and len({str(v) for v in selected[axis]}) < len(rows):
                choice="table"
                plan["repairs"].append(dict(section=pos,action="duplicate categories: kept all rows in table; use a unique category for chart"))
            elif view.get("rowUnits"):
                choice="table"
            elif (len(numeric)==1 and fields[0] not in numeric and "unitField" not in s
                    and not opts.get("unit") and not opts.get("format") and not units
                    and mixed_annotations([r[0] for r in rows])):
                choice="table"
                plan["repairs"].append(dict(section=pos,action="possible mixed category units: table. Confirm unitField for charts"))
            elif len(rows)==1 and numeric and s.get("intent")!="composition":
                choice="kpi"
            elif "chartType" not in s and "unitField" not in s and not s.get("intent") in ("trend","relationship","composition") and (
                    len(numeric)==1 and len(magnitudes)>2 and max(magnitudes)>100*min(magnitudes)):
                choice="table"
                plan["repairs"].append(dict(section=pos,action="show full values instead of compressing small marks"))
            elif scene=="reconciliation" or len(rows)>24 or not numeric or len(fields)>5:
                choice="table"
            elif "x" not in s and "columns" not in s and "charts" not in s:
                keys = [record[0] for record in rows]
                if (len(fields)==2 and numeric==fields[1:] and 2<=len(keys)<=24 and
                        all(isinstance(x,str) and x.strip() and len(x)<=48 for x in keys) and
                        len(set(keys))==len(keys) and all(type(r[1]) in (float,int) for r in rows) and
                        not set(view)&{"compare","totals"} and s.get("intent")!="relationship"):
                    s.update(x=fields[0], y=numeric)
                    choice="chart"
                else:
                    choice="table"
        if choice=="auto" and "fields" in view and not set(s)&{"x","columns","charts"}:
            choice="table"
        if choice=="auto" and s.get("chartType") not in (None,"auto"):
            choice="chart"
        if ("columns" in s and not opts.get("unit") and not opts.get("format") and s.get("intent")!="composition"
                and s.get("chartType") in (None,"auto") and choice not in ("chart","reconcile","table")):
            choice="kpi" if len(rows)==1 else "table"
        if choice in ("table","kpi","returns","reconcile","risk","dashboard","ledger") and "charts" not in s:
            for k in ("row","columns","x","y","unitField","chartType","intent","options"):
                s.pop(k,None)
            s.pop("tableRef",None)
            if "conclusion" in s:
                s["tableRef"]=ref
            s["charts"]=[]
        elif "x" in s and "y" in s and "unitField" not in s:
            ys = [field(f) for f in s["y"]]
            if choice=="ranking":
                s["intent"]="ranking"
            distinct={units[k] for k in ys if units.get(k)}
            if len(distinct)>1 and (opts.get("unit") or opts.get("format") in ("fraction","percent")):
                raise ValueError("Conflicting shared format. Remove options.unit/format and use per-field units")
            # Several measures across multiple categories do not define a single
            # whole. Preserve all values on a grouped axis only with a shared unit.
            if (s.get("intent") == "composition" and s.get("chartType") in (None, "auto")
                    and len(ys) > 1 and len(rows) > 1
                    and (opts.get("unit") or opts.get("format") in ("percent", "fraction"))):
                s["intent"] = "comparison"
                plan["repairs"].append(dict(section=pos, action="shared-unit measures by category -> comparison"))
            if len(ys)>1 and not opts.get("unit") and opts.get("format") in (None,"number"):
                by_unit={}
                for k in ys:
                    by_unit.setdefault(("unit",units[k]) if units.get(k) else ("field",k),[]).append(k)
                s["charts"]=[dict(tableRef=ref,x=s["x"],y=cols,intent=s.get("intent","auto"),
                                  options=dict(opts,**({"unit":u} if how=="unit" else {})),
                                  **({"chartType":s["chartType"]} if "chartType" in s else {}))
                             for (how,u),cols in by_unit.items()]
                for k in ("x","y","intent","chartType","options"):
                    s.pop(k,None)
                if len(by_unit)>1:
                    plan["repairs"].append(dict(section=pos,action="separate axes by declared unit or field"))
            elif len(ys)==1 and ys[0] in units and not opts.get("format"):
                s["options"]=dict(opts,unit=units[ys[0]])
        view["kind"]=choice
    share_labels(plan, spec["sections"], catalog)
    require(len(encode(plan).encode()) <= 720000, "Reduce report data projections before embedding")
    return plan, clean


def assets(plan):
    style=(ASSETS/"report.css").read_text("utf8")
    client=(ASSETS/"report.js").read_text("utf8")
    return '<style>'+style+'</style>', '<script id="report-spec" type="application/json">'+encode(plan)+'</script><script>'+client+'</script>'
