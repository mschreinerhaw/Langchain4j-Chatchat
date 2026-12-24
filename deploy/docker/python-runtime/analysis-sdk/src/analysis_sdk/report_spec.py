"""ReportSpec v2. Render only explicit projections of verified task-local results."""
import json
import math
import re
from pathlib import Path
from datetime import date
from decimal import Decimal
from .frontend_chart import bound_number, require

ASSETS = Path("/opt/chatchat/report-spec")
if not ASSETS.is_dir():
    ASSETS = next((p/"frontend-resource-hub/report-assets/spec2" for p in Path(__file__).parents
                   if (p/"frontend-resource-hub/report-assets/spec2").is_dir()), ASSETS)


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


def normalize(spec, read, bindings):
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
    plan = dict(version=2, tier=tier, layout=layout, scene=scene, sections=[], repairs=[])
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
        require(kind in ("auto","chart","table","kpi","reconcile","risk","ranking","returns"), "Unknown component")
        require(view.get("span","auto") in ("half","full","auto"), "Use span half or full")
        require(isinstance(view.get("link",""), str), "Use link to identify a shared key domain")
        ref = s.get("tableRef",spec.get("tableRef"))
        view.update(kind=kind)
        plan["sections"].append(view)
        clean["sections"].append(s)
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
        require(isinstance(labels, dict) and all(
            k in fields and isinstance(v, str) and v.strip() and len(v) <= 60
            for k, v in labels.items()), f"Section {pos}: map labels from selected fields to readable names")
        labels = {k: v.strip() for k, v in labels.items()}
        require(len({labels.get(k, k) for k in fields}) == len(fields),
                f"Section {pos}: use distinct display labels")
        if labels:
            view["labels"] = labels
        missing = [k for k in fields if placeholder(labels.get(k, k))]
        if missing:
            plan.setdefault("missingLabels", []).append(dict(section=pos, fields=missing))
        row = s.get("row")
        if row is not None:
            require(type(row) is int and 1 <= row <= frame.height, "Check selected row")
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
        if view.get("compare"):
            a,b = view["compare"]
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
        if kind == "auto" and tier in ("smart","quality") and s.get("chartType") in (None,"auto"):
            magnitudes = [abs(v) for row_values in rows for v in row_values
                          if type(v) in (float,int) and v]
            if view.get("rowUnits"):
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
        if choice in ("table","kpi","returns","reconcile","risk") and "charts" not in s:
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
    require(len(encode(plan).encode()) <= 720000, "Reduce report data projections before embedding")
    return plan, clean


def assets(plan):
    style=(ASSETS/"report.css").read_text("utf8")
    client=(ASSETS/"report.js").read_text("utf8")
    return '<style>'+style+'</style>', '<script id="report-spec" type="application/json">'+encode(plan)+'</script><script>'+client+'</script>'
