"""Assemble an offline narrative and multiple bound charts in a single authorized call."""
import hashlib
import json
import os
import re
import sys
from decimal import Decimal, localcontext
from html import escape
from string import Template

from . import AnalysisError, charts, read_table, tables
from .dashboard import read_regular
from .report_spec import PreflightError
from .frontend_chart import REPORT_INTENTS, THEMES, TYPES, VISUAL, OutputConflict, bound_number, financial_script, label, prepare, publish, require


def prose(value):
    require(isinstance(value, str) and len(value) <= 5000, "Use plain text up to 5000 characters")
    return f"<p>{escape(value)}</p>" if value.strip() else ""


def metric_values(spec, read, bindings):
    """Resolve exact numeric cells. Never infer a row, evaluate code or interpolate HTML."""
    metrics = spec.get("metrics", {})
    require(isinstance(metrics, dict) and len(metrics) <= 48, "Use at most 48 named metrics")
    values = {}
    for name, item in metrics.items():
        require(re.fullmatch(r"[\w-]{1,48}", name) and isinstance(item, dict)
                and not set(item) - {"tableRef", "field", "where", "minusWhere", "decimals", "percentOf", "label"}
                and ("label" not in item or label(item["label"])),
                "Use named metrics with field, tableRef, optional where, minusWhere and decimals")
        ref = item.get("tableRef", spec.get("tableRef"))
        require(isinstance(ref, str) and re.fullmatch(r"(?:result:)?r_[a-f0-9]{20}", ref),
                f"Metric {name}: use a registered SQL resultTable")
        ref = ref.removeprefix("result:")
        frame = read("result:" + ref)
        field = item.get("field")
        require(label(field) and field in frame.columns and frame.height <= 2000,
                f"Metric {name}: use an exact field on a result of at most 2000 rows")
        decimals = item.get("decimals")
        require(decimals is None or type(decimals) is int and 0 <= decimals <= 12,
                f"Metric {name}: decimals must be 0–12")

        def cell(where, column=field):
            require(isinstance(where, dict) and len(where) <= 8 and all(
                k in frame.columns and type(v) in (str, int, float, bool) for k,v in where.items()),
                f"Metric {name}: use exact key/value filters")
            indices = [0] if frame.height == 1 and not where else []
            if where:
                for i, row in enumerate(frame.select(list(where)).iter_rows(named=True)):
                    if all(type(row[k]) is type(v) and row[k] == v for k,v in where.items()):
                        indices.append(i)
                        if len(indices) > 1:
                            break
            require(len(indices) == 1, f"Metric {name}: where must match exactly one row")
            value = bound_number(frame[column][indices[0]])
            require(type(value) in (int, float, Decimal) and Decimal(str(value)).is_finite(),
                    f"Metric {name}: expected a finite number")
            return Decimal(str(value))

        value = cell(item.get("where", {}))
        if "minusWhere" in item:
            with localcontext() as ctx:
                ctx.prec = 768
                value -= cell(item["minusWhere"])
        if "percentOf" in item:
            denominator = item["percentOf"]
            require(isinstance(denominator, dict) and set(denominator) <= {"field", "where"}
                    and label(denominator.get("field", field)) and denominator.get("field", field) in frame.columns,
                    f"Metric {name}: percentOf needs a numeric field and optional where")
            divisor = cell(denominator.get("where", item.get("where", {})), denominator.get("field", field))
            require(divisor != 0, f"Metric {name}: zero percentage denominator")
            with localcontext() as ctx:
                ctx.prec = 768
                value = value * 100 / divisor
            if decimals is None:
                decimals = 2
        text = format(value, ",f" if decimals is None else f",.{decimals}f")
        if "percentOf" in item:
            text += "%"
        values[name] = text
        bindings.append(dict(mode="metric", name=name, **item, resultTable=ref, displayed=text))
    return values


def revision(request):
    """Apply a bounded change to an immutable recipe. Never trust stored models or paths."""
    extra = set(request) - {"base", "changes", "fileName"}
    require(extra <= {"title","summary","sourceNote","theme","tableRef","metrics","scene","layout","version"},
            "Send base + changes or a new report without base. Omit fileName to get a fresh path.")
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
    if isinstance(spec, dict):
        spec.pop("_catalogDigest", None)
    require(isinstance(spec, dict) and isinstance(spec.get("sections"), list), "Invalid base report")
    if extra:
        require(spec.get("version")==2 and type(request.get("version",2)) is int and request.get("version",2)==2,
                "Do not change the report version in a revision")
        for key in extra:
            spec[key] = request[key]
    spec.pop("fileName", None)
    if "fileName" in request:
        spec["fileName"] = request["fileName"]
    for change in changes:
        require(isinstance(change, dict) and set(change) <= {"section", "chart", "set","replace"} and type(change.get("replace",False)) is bool
                and isinstance(change.get("set"), dict) and change["set"], "Use section, optional chart and set")
        require("chart" not in change or "section" in change, "Select a section for this chart")
        target = spec
        if (spec.get("version") == 2 and type(change.get("section")) is int
                and change["section"] == len(spec["sections"]) + 1 and "chart" not in change
                and label(change["set"].get("title"))):
            require(len(spec["sections"]) < 20, "Report already has 20 sections")
            spec["sections"].append(dict(change["set"]))
            continue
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
            allowed = {"title", "summary", "sourceNote", "theme", "tableRef", "metrics"}
            if spec.get("version")==2:
                allowed.update(("scene","layout"))
            # A complete new data section has no legal report-level meaning.
            # Never overwrite or infer a target for a partial or conflicting edit.
            if (spec.get("version") == 2 and label(values.get("title"))
                    and isinstance(values.get("tableRef"), str)
                    and (values.get("fields") or (values.get("x") and values.get("y")))
                    and not set(values) & {"summary","sourceNote","theme","scene","metrics"}
                    and all(s.get("title") != values["title"] for s in spec["sections"])):
                require(len(spec["sections"]) < 20, "Report already has 20 sections")
                spec["sections"].append(dict(values))
                continue
            require(set(values) <= allowed,
                    f"Select a 1-based section to edit or section {len(spec['sections'])+1} to append a new titled section")
            require(all(values[k]==request[k] for k in extra.intersection(values)), "Conflicting report changes")
        if "chart" in change:
            if "intent" in values and "chartType" not in values:
                target.pop("chartType", None)
            if "data" in values:
                for field in ("tableRef", "x", "y"):
                    target.pop(field, None)
            elif set(values) & {"tableRef", "x", "y"}:
                data = target.pop("data", None)
                if isinstance(data, dict) and "tableRef" in data:
                    target.update(data)
        if change.get("section") and not change.get("chart") and change.get("replace"):
            target.clear()
        target.update(values)
    return spec


def suggested_section(frame, name, title=None, chart_type=None, x=None, y=None, intent="auto", labels=None):
    """Produce an editable, bounded section only for unambiguous registered rows."""
    import polars as pl
    require(isinstance(name, str) and re.fullmatch(r"r_[a-f0-9]{20}", name)
            and 1 <= frame.height <= 2000, "Use a registered, nonempty result of up to 2000 rows")
    require(chart_type in (None, "auto") or chart_type in TYPES,
            "Unknown chartType. Use auto or one of " + ", ".join(TYPES))
    columns = frame.columns
    measures = []
    dimensions = []
    for i, dtype in enumerate(frame.dtypes[:32]):
        if dtype.is_numeric():
            measures.append(i)
        elif dtype == pl.String or dtype == pl.Date or isinstance(dtype, pl.Datetime):
            dimensions.append(i)
    def cell(row, col):
        return "{{cell:" + name + ":" + str(row+1) + ":" + str(col+1) + "}}"

    def display(field):
        value = (labels or {}).get(field, field)
        return value if label(value) and "{" not in value and "}" not in value else field

    def safe_label(i):
        field = columns[i]
        return label(field) and len(field) <= 48 and "{" not in field and "}" not in field

    if frame.height == 1 and chart_type is None and x is None and y is None:
        metrics = [i for i in measures if safe_label(i) and frame[0,i] is not None
                   and Decimal(str(frame[0,i])).is_finite()][:4]
        require(metrics, "No scalar numeric cells")
        return dict(title=title or " / ".join(display(columns[i]) for i in metrics)[:120],
                    conclusion=" / ".join(display(columns[i]) + " " + cell(0,i) for i in metrics))

    if x is None:
        require(len(dimensions) == 1, "Choose x explicitly")
        x = dimensions[0]+1
    if y is None:
        require(measures, "Choose a numeric series")
        y = [measures[0]+1]
    require(isinstance(y,list) and 1 <= len(y) <= 4, "Use explicit charts for more than four series")
    model, source = prepare(dict(chartType=chart_type, data=dict(tableRef="result:"+name,x=x,y=y)),
                            reader=lambda _: frame, report_intent=intent)
    kind = model["kind"]
    require(source["x"] not in source["y"], "Select distinct category and measure fields")
    ranges = []
    for field in source["y"]:
        col = columns.index(field)
        require(safe_label(col), "Use explicit charts for long labels")
        values = frame[field].to_list()
        indices = [i for i,v in enumerate(values) if v is not None]
        lo, hi = min(indices, key=values.__getitem__), max(indices, key=values.__getitem__)
        text = display(field) + " " + cell(lo,col)
        if values[lo] != values[hi]:
            text += " \u2013 " + cell(hi,col)
        ranges.append(text)
    return dict(title=title or " / ".join(map(display, source["y"]))[:120], tableRef=name,
                conclusion=" \u00b7 ".join(ranges), charts=[dict(chartType=kind, x=x, y=y)])


def rank_conflicts(text, models, section):
    """Advisory only. Check explicit percentages against an unambiguous series.

    Never infer the subject of a claim, replace prose or treat a match as proof.
    """
    if not isinstance(text, str):
        return []
    issues = []
    for clause in re.split(r"[。；;！？!?\n]", text):
        cues = re.findall(r"次低|次高|最低|最高|最小|最大|\b(?:lowest|highest|minimum|maximum)\b", clause, re.I)
        if len(cues) != 1 or re.search(r"并非|不是|不低于|不高于|\b(?:not|second)\b", clause, re.I):
            continue
        cue = cues[0].lower()
        low = cue in {"最低", "次低", "最小", "lowest", "minimum"}
        rank = int(cue in {"次低", "次高"})
        for literal in re.findall(r"(?<![\w.])([+-]?\d{1,12}(?:\.\d{1,8})?)\s*[%％]", clause, re.ASCII):
            number = Decimal(literal)
            candidates = []
            for chart, model in enumerate(models, 1):
                opts = model.get("options") or {}
                if opts.get("unit") not in (None, "", "%", "％"):
                    continue
                factor = 100 if opts.get("format") == "fraction" else 1
                for index, values in enumerate(model["values"], 1):
                    levels = sorted({Decimal(str(v))*factor for v in values if type(v) in (int, float)},
                                    reverse=not low)
                    if number in levels and len(levels) > rank:
                        candidates.append((chart,index,levels[rank]))
            if len(candidates) == 1:
                chart, index, expected = candidates[0]
                if number != expected and abs(number-expected) >= Decimal(5).scaleb(number.as_tuple().exponent-1):
                    issues.append(dict(section=section, chartInSection=chart, series=index,
                                       rank=("min" if low else "max")+("2" if rank else ""),
                                       statedPercent=literal, chartPercent=str(expected)))
                    if len(issues) == 4:
                        break
        if len(issues) == 4:
            break
    return issues


def chart_ranks(models):
    """Bounded independent check of distinct ranks, including sparse series."""
    result = []
    for chart, model in enumerate(models, 1):
        for series, values in enumerate(model["values"], 1):
            cells = [(i, v) for i, v in enumerate(values, 1) if type(v) in (int, float)]
            levels = sorted({v for _, v in cells})
            if len(levels) < 2:
                continue
            record = dict(chart=chart, series=series)
            for key, v in zip(("min","min2","max","max2"), (levels[0],levels[1],levels[-1],levels[-2])):
                hits = [i for i, value in cells if value == v]
                record[key] = [v, len(hits), hits[:6]]
            result.append(record)
            if len(result) == 6:
                return result
    return result


def chart_ties(models):
    """Only report arithmetic in row order. Never infer the meaning of the order."""
    result = []
    for chart, model in enumerate(models, 1):
        for series, values in enumerate(model["values"], 1):
            if len(values) < 3 or not all(type(v) in (int, float) for v in values):
                continue
            with localcontext() as context:
                context.prec = 50
                data = [Decimal(str(v)) for v in values]
                if not all(v.is_finite() for v in data):
                    continue
                changes = [b-a for a, b in zip(data, data[1:])]
            for kind, nums in (("value", data), ("adjacentDelta", changes)):
                if min(nums) == max(nums) == 0:
                    continue
                for op, value in (("min", min(nums)), ("max", max(nums))):
                    if op == "max" and min(nums) == value:
                        continue
                    rows = [i for i, n in enumerate(nums, 1 if kind == "value" else 2) if n == value]
                    if len(rows) > 1:
                        result.append(dict(chart=chart, series=series, kind=kind,
                                           operation=op, value=str(value), count=len(rows),
                                           endRows=rows[:12]))
                        if len(result) >= 8:
                            return result
    return result


def claim_conflicts(texts, views):
    """Review literal label/value pairs against unambiguous, displayed cells only."""
    labels = {}
    for section, view in enumerate(views, 1):
        fields, rows = view.get("fields", []), view.get("rows", [])
        numeric = view.get("numeric", [])
        if not fields or not rows:
            continue
        for column, field in enumerate(fields):
            if field not in numeric:
                continue
            for row, record in enumerate(rows, 1):
                if type(record[column]) not in (int, float):
                    continue
                names = [field] if len(rows)==1 else []
                if len(numeric)==1 and fields[0] not in numeric:
                    names.append(record[0])
                unit = view.get("units", {}).get(field, "")
                if view.get("rowUnits"):
                    unit = view["rowUnits"][row-1]
                for name in names:
                    if isinstance(name, str) and 2 <= len(name.strip()) <= 64:
                        values = labels.setdefault(name.strip(), {})
                        values.setdefault((str(record[column]), unit), (section, row, column+1))
    issues = []
    for index, text in enumerate(texts):
        local = views[index-1] if 0 < index <= len(views) else {}
        ambiguous = set()
        if len(local.get("numeric", [])) > 1:
            # A row with several measures cannot be checked against a different
            # section's single-series chart merely because its category matches.
            ambiguous = {v.strip() for row in local.get("rows", []) for v in row if isinstance(v, str)}
        plain = re.sub(r"\{\{[^{}]*\}\}", " ", text or "")
        for match in re.finditer(r"(?<![\d.,])[-+]?(?:\d{1,3}(?:,\d{3})+|\d+)(?:\.\d+)?(?![\d.,%％万亿千])", plain):
            prefix = re.sub(r"[\s:：=]*$", "", plain[max(0, match.start()-80):match.start()])
            prefix = re.sub(r"(?:为|是|共计|合计|达到)$", "", prefix).rstrip() if prefix not in labels else prefix
            name = next((prefix[-i:] for i in range(min(64,len(prefix)),1,-1) if prefix[-i:] in labels), None)
            if not name or name in ambiguous or len(labels[name]) != 1:
                continue
            (actual, unit), location = next(iter(labels[name].items()))
            suffix = re.match(r"[a-zA-Z\u4e00-\u9fff]+", plain[match.end():].lstrip())
            if suffix and (not unit or not suffix[0].startswith(unit)):
                continue
            claimed = match.group().replace(",", "")
            if len(claimed)>32 or Decimal(actual)==Decimal(claimed):
                continue
            issues.append(dict(textSection=index, fieldOrLabel=name, claimed=claimed, displayed=actual,
                               sourceSection=location[0], row=location[1], column=location[2]))
            if len(issues)>=5:
                return issues
    return issues


def interpretation_conflicts(texts, views):
    """Advisory checks only. Never infer temporal order or causation from a difference."""
    issues = []
    for index, text in enumerate(texts):
        view = views[index-1] if index else {}
        rows, fields = view.get("rows", []), view.get("fields", [])
        names = {k:view.get("labels",{}).get(k,k) for k in fields}
        for clause in re.split(r"[。！？；;\n]", text or ""):
            if re.search(r"导致|归因于|源于|造成|由于|caused by|attributable to", clause, re.I) and not re.search(
                    r"不能|无法|尚未|未能|不代表|不足以|可能|假设|待验证|cannot|may be", clause, re.I):
                issues.append(dict(textSection=index,check="causality requires independent evidence or qualification"))
            if (re.search(r"长期|一贯|惯常|典型的|习惯性|habitual|long.term pattern", clause, re.I)
                    and not re.search(r"无法|不能|不足|不代表|不宜|未能|cannot|insufficient", clause,re.I)):
                issues.append(dict(textSection=index,check="Verify repeated observations across periods before generalizing behavior. Limit the statement to observed dates if unverified."))
            if not rows:
                continue
            if view.get("compare"):
                a,b = view["compare"]
                for left,right in ((a,b),(b,a)):
                    pattern = re.escape(names[left])+r"\s*(?:均|全部|始终)(高于|低于|等于)\s*"+re.escape(names[right])
                    match = re.search(pattern,clause)
                    if match:
                        for n,row in enumerate(rows,1):
                            x,y = row[fields.index(left)],row[fields.index(right)]
                            if type(x) not in (int,float) or type(y) not in (int,float) or not {
                                    "高于":x>y,"低于":x<y,"等于":x==y}[match[1]]:
                                issues.append(dict(textSection=index,check="comparison",fields=[left,right],row=n))
                                break
            if view.get("rowUnits") or len(rows)<2:
                continue
            for key in view.get("numeric",[]):
                match = re.search(re.escape(names[key])+r"\s*(持续|逐期|连续|逐月|逐年)(上升|增长|下降|减少)",clause)
                if not match:
                    continue
                col = fields.index(key)
                up = match[2] in ("上升","增长")
                for n,(prev,curr) in enumerate(zip(rows,rows[1:]),2):
                    a,b = prev[col],curr[col]
                    if type(a) not in (int,float) or type(b) not in (int,float) or (b<=a if up else b>=a):
                        issues.append(dict(textSection=index,check="strict trend in displayed order",field=key,rows=[n-1,n]))
                        break
            if len(issues)>=6:
                return issues[:6]
    return issues[:6]


def equation_conflicts(texts):
    """Advisory for explicit additive equations, including labels before each operand."""
    number = r"([+-]?(?:[0-9]{1,3}(?:,[0-9]{3})+|[0-9]+)(?:\.[0-9]+)?)"
    term = number + r"\s*([A-Za-z%\u4e00-\u9fff]{0,8})"
    label = r"\s*[^0-9+=\-，。,;；\n]{0,32}"
    expression = re.compile(r"(?<![0-9.,])" + term + r"\s*([+\-])" + label + term + r"\s*=" + label + term)
    issues = []
    for index, text in enumerate(texts):
        # Compare exactly two same-unit amounts and an explicit combined total.
        # Do not guess which numbers belong to a longer list.
        for sentence in re.split(r"[。；;！!？?\n]", text or ""):
            total = re.search(r"(?:二者|两者|两项|两数)[^0-9。；]{0,16}?(?:合计|总计|之和|相加)(?:为|是|等于|=|：)?\s*", sentence)
            if not total:
                continue
            amounts = list(re.finditer(number, sentence))
            if len(amounts)!=3 or not amounts[1].end()<=total.start() or amounts[2].start()!=total.end():
                continue
            if any(len(m[1])>32 or re.match(r"\s*[%％万亿千]", sentence[m.end():]) for m in amounts):
                continue
            units = [re.match(r"\s*([a-zA-Z\u4e00-\u9fff]*)", sentence[m.end():])[1] for m in amounts]
            if len(set(units))>1:
                continue
            with localcontext() as ctx:
                ctx.prec = 70
                a,b,c = [Decimal(m[1].replace(",", "")) for m in amounts]
                if a+b != c:
                    issues.append(dict(textSection=index, expression=sentence[:160],
                                       expected=str(a+b), check="verify two-term total and scope"))
                    if len(issues)==4:
                        return issues
        for match in expression.finditer(text or ""):
            a, u, op, b, v, c, w = match.groups()
            if max(map(len, (a,b,c))) > 32:
                continue
            # An equation can state its common unit only once, after the result.
            # Do not parse a trailing sentence as a mismatch between bare operands.
            if (u or v) and len({u,v,w})>1:
                reason = "check units"
            else:
                left, right, total = [Decimal(n.replace(",", "")) for n in (a,b,c)]
                with localcontext() as ctx:
                    ctx.prec = 70
                    if (left+right if op=="+" else left-right)==total:
                        continue
                reason = "check total or rounding"
            issues.append(dict(textSection=index, expression=match[0][:160], check=reason))
            if len(issues)==4:
                return issues
    return issues


def possible_tie_conflicts(text, ties):
    """Advisory only for a literal magnitude with one unambiguous tied count."""
    digits = dict(zip("一二两三四五六七八九十", (1,2,2,3,4,5,6,7,8,9,10)))
    for clause in re.split(r"[。；;！？!?\n]", text):
        if "并列" not in clause or re.search("并非|不是|未并列", clause):
            continue
        clause = re.sub(r"第\s*\d+(?:\s*[-–—~至到]\s*\d+)?\s*(?:行|项|组|次)", "", clause)
        # A second range in the same sentence has its own count and value.
        prefix = re.search(r"前([0-9]{1,4}|[一二两三四五六七八九十])(?:个)?(?:步|段|项|组|行|环节)",clause)
        if prefix:
            clause = re.split(r"[，,]\s*(?:后|其余|剩余|[^，,]{1,20}后)",clause[prefix.start():],1)[0]
        marked = [prefix[1]] if prefix else re.findall(r"(?<![0-9一二两三四五六七八九十])([0-9]{1,4}|[一二两三四五六七八九十])\s*(?:个|项|处|次|组|行)", clause)
        if len(marked) != 1:
            continue
        claimed = digits.get(marked[0]) or int(marked[0])
        nums = {Decimal(n) for n in re.findall(r"(?<![\d.])\d+(?:\.\d+)?(?![\d.])", clause)}
        matches = {(abs(Decimal(t["value"])), t["count"]) for t in ties
                   if abs(Decimal(t["value"])) in nums - {claimed}}
        if len(matches)==1:
            magnitude, count = matches.pop()
            if claimed != count:
                return dict(claimed=claimed, magnitude=str(magnitude), observed=count,
                            action="Check tied row count against evidence and row order. Bind an SQL result before publishing.")


def tie_repair(conflict, views):
    """Suggest bindings only for a projected column with matching full-result extremes."""
    magnitude = Decimal(conflict["magnitude"])
    for index, view in enumerate(views, 1):
        rows = view.get("rows", [])
        fields = view.get("fields", [])
        if len(rows) < 2 or not fields or fields[0] in view["numeric"]:
            continue
        if not all(isinstance(r[0], str) and r[0].strip() for r in rows):
            continue
        for name in view["numeric"]:
            col = fields.index(name)
            data = [row[col] for row in rows if row[col] is not None]
            if not data or not all(type(x) in (int, float) for x in data):
                continue
            for op, value in (("min",min(data)), ("max",max(data))):
                if abs(Decimal(str(value))) != magnitude or data.count(value) != conflict["observed"]:
                    continue
                if any(c in name+fields[0] for c in ":{}") or name.isdigit() or fields[0].isdigit():
                    continue
                return dict(section=index, field=name, count="{{stat:count"+op+":"+name+"}}",
                            labels="{{stat:arg"+op+":"+name+":"+fields[0]+"}}",
                            note="Check scope and order. Use both bindings in this section instead of retyping the list.")


def generate(spec):
    if isinstance(spec, dict) and "base" in spec:
        spec = revision(spec)
    from . import report_spec
    require(isinstance(spec,dict), "Use a ReportSpec object")
    extra = set(spec)-{"version","layout","scene","title","summary","sourceNote","sections","theme","tableRef","fileName","metrics"}
    if spec.get("version")!=2:
        require(not extra, "Use title, summary, sections, theme, tableRef and fileName")
    sections, theme = spec.get("sections"), spec.get("theme", "financial-light")
    if spec.get("version") != 2:
        require(label(spec.get("title")) and theme in THEMES, "Provide a title and supported theme")
    require(isinstance(sections,list) and 1 <= len(sections) <= 20, "Provide 1–20 sections")
    repairs = []
    errors = [f"Report: unknown keys {str(sorted(extra))[:160]}"] if extra else []
    normalized = []
    for pos, section in enumerate(sections, 1):
        if not isinstance(section,dict) and spec.get("version")==2:
            errors.append(f"Section {pos}: provide a section object")
            normalized.append({})
            continue
        require(isinstance(section, dict), f"Section {pos}: use an object with title and conclusion or charts")
        section = dict(section)
        aliases = set(section).intersection(("markdown", "text", "content"))
        if spec.get("version")==2:
            if aliases and (len(aliases)!=1 or "conclusion" in section or not isinstance(section[next(iter(aliases))],str)):
                errors.append(f"Section {pos}: conflicting text fields. Use one plain text field: conclusion")
                aliases.clear()
        if aliases:
            require(len(aliases)==1 and "conclusion" not in section,
                    f"Section {pos}: conflicting text fields {sorted(aliases | (set(section) & {'conclusion'}))}. Merge into conclusion only.")
            key = aliases.pop()
            require(isinstance(section[key], str), f"Section {pos}: {key} must be plain text. Use conclusion for prose.")
            section["conclusion"] = section.pop(key)
            repairs.append(dict(section=pos, action=key+" -> conclusion (plain text)"))
        if (spec.get("version")==2 and section.get("component") in ("text","narrative","risk")
                and "rows" in section and not set(section) & {"fields","x","y","columns","charts","tableRef"}):
            items = section.pop("rows")
            intro = section.get("conclusion","")
            if isinstance(intro,str) and isinstance(items,list) and items and all(
                    isinstance(v,str) and v.strip() or isinstance(v,dict) and set(v)=={"item","detail"} and
                    all(isinstance(k,str) and k.strip() for k in v.values()) for v in items):
                lines = [v if isinstance(v,str) else v["item"]+" \u2014 "+v["detail"] for v in items]
                section["conclusion"] = "\n".join(([intro] if intro.strip() else []) + lines)
                repairs.append(dict(section=pos, action="display text items as commentary, not calculated evidence"))
            else:
                errors.append(f"Section {pos}: rows must contain plain strings or item/detail text pairs")
        normalized.append(section)
    original_spec = spec = dict(spec, sections=normalized)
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

    values = None
    if spec.get("version") == 2:
        try:
            binding_issues = ()
            report_spec.preflight(spec, read, repairs)
        except PreflightError as exc:
            errors.extend(exc.issues)
            binding_issues = exc.binding_issues
        # Resolve independent metrics once, preserving their evidence for rendering.
        values = {}
        metrics = spec.get("metrics", {})
        if not isinstance(metrics,dict) or len(metrics)>48:
            errors.append("Use at most 48 named metrics")
        else:
            for name, item in metrics.items():
                if any(e.startswith(f"Metric {name}:") for e in errors):
                    continue
                try:
                    values.update(metric_values(dict(spec,metrics={name:item}),read,bindings))
                except (ValueError,AnalysisError,TypeError,KeyError) as error:
                    detail = str(error)[:180] if type(error) is ValueError else "check binding"
                    errors.append(detail if detail.startswith("Metric ") else f"Metric {name}: {detail}")
        if errors:
            raise PreflightError(errors, binding_issues)
    catalog, catalog_digest = report_spec.field_catalog() if spec.get("version")==2 else ({},None)
    plan, spec = report_spec.normalize(spec, read, bindings, catalog)
    if plan and catalog_digest:
        original_spec = dict(original_spec, _catalogDigest=catalog_digest)
        if catalog_digest=="invalid":
            repairs.append(dict(action="invalid work/catalog.json ignored; check version, tables and unique keys"))
    layout = None
    if plan:
        layout = {k: Template(v) for k, v in json.loads(
            (report_spec.ASSETS / "layout.json").read_text("utf8")).items()}
    if plan:
        plan["repairs"][:0] = repairs
    sections = spec["sections"]
    # Expand shorthand before saving, so a later chart edit has a concrete target.
    expanded = []
    for section in sections:
        # Shorthand and nested charts share the report-level default. Do not bind narrative sections.
        if (isinstance(section,dict) and "tableRef" not in section and "tableRef" in spec
                and "charts" not in section and {"x","y","chartType","columns","intent"}.intersection(section)):
            section = dict(section, tableRef=spec["tableRef"])
        if isinstance(section, dict) and "unitField" in section:
            require(not set(section)-{"title","tableRef","x","y","unitField","intent","chartType","conclusion","options"}
                    and {"x","y"} <= set(section), "Use unitField with x and y on a section")
            section = dict(section)
            section["charts"] = [{k:section.pop(k) for k in ("x","y","unitField","chartType","intent","options")
                                  if k in section}]
        if isinstance(section,dict) and "columns" in section:
            require(not set(section)-{"title","conclusion","tableRef","columns","row","chartType","intent","options"},
                    "Use columns without x, y or charts for a one-row result")
            section = dict(section)
            section["charts"] = [{k:section.pop(k) for k in ("columns","row","chartType","intent","options") if k in section}]
        if (isinstance(section, dict) and "tableRef" in section
                and not set(section)-{"tableRef","title","chartType","x","y","conclusion","intent","options"}
                and ("conclusion" not in section or {"chartType","x","y","intent"}.intersection(section))):
            original = section
            ref = section["tableRef"]
            require(isinstance(ref, str) and re.fullmatch(r"r_[a-f0-9]{20}", ref),
                    "Short sections need a registered resultTable")
            if "title" in section:
                require(label(section["title"]), "Invalid section title")
            if (section.get("intent")=="composition" and section.get("chartType") in (None,"auto")
                    and isinstance(section.get("y"), list) and len(section["y"])>1):
                raise ValueError("For one snapshot replace x,y with row (1-based) and columns (numeric field names). "
                                 "For category weights use x and a single y.")
            section = suggested_section(read("result:" + ref), ref, section.get("title"), section.get("chartType"),
                                        section.get("x"), section.get("y"),section.get("intent","auto"),
                                        plan["sections"][len(expanded)].get("labels") if plan else None)
            for key in ("options","intent"):
                if key in original:
                    require(section.get("charts"), "Choose columns to chart one row")
                    section["charts"][0][key] = original[key]
            if "conclusion" in original:
                section["conclusion"] = original["conclusion"]
        expanded.append(section)
    sections = expanded
    spec = dict(spec, sections=sections)
    recipe = json.dumps(dict(original_spec,version=2) if plan else spec, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":")).encode()
    require(len(recipe) <= 1048576, "Report specification too large")
    key = hashlib.sha256(recipe).hexdigest()
    if values is None:
        values = metric_values(spec, read, bindings)
    cells = {}
    used_metrics = set()
    tied = {}
    label_bindings = set()
    literal_sections = []
    conflicts, units_unknown = [], []

    def chart_value(match):
        # These are the actual ECharts arrays after row and unit selection.
        token = match[0]
        if token in cells:
            return cells[token]
        index, series = int(match[1]), int(match[3])
        require(1 <= index <= len(models), "Reference an existing chart by 1-based position")
        model = models[index-1]
        require(1 <= series <= len(model["values"]), "Check 1-based chart series")
        raw = model["values"][series-1]
        require(all(v is None or type(v) in (int,float) for v in raw), "Use a scalar series")
        op = match[2]
        with localcontext() as ctx:
            ctx.prec=768
            nums = [None if v is None else Decimal(str(v)) for v in raw]
            if op.endswith("Delta"):
                require(None not in nums and len(nums)>1, "Ordered deltas require two or more complete observations")
                nums = [None]+[b-a for a,b in zip(nums,nums[1:])]
            if op in ("first","last"):
                extreme=nums[0 if op=="first" else -1]
                require(extreme is not None, "Missing chart endpoint")
                hits=[1 if op=="first" else len(nums)]
            else:
                valid=[n for n in nums if n is not None]
                require(valid,"No observed chart values")
                extreme=(min if "min" in op else max)(valid)
                hits=[i for i,n in enumerate(nums,1) if n==extreme]
            if op.startswith("arg"):
                text=", ".join(str(model["categories"][i-1]) for i in hits)
                require(len(text)<=1000 and "{" not in text and "}" not in text, "Summarize long or templated labels in SQL")
                label_bindings.add(token)
            elif op.startswith("count"):
                text=str(len(hits))
            else:
                text=format(extreme*(100 if model["options"].get("format")=="fraction" else 1),",f")
        require(len(values)+len(cells)<48, "Use at most 48 report metrics")
        bindings.append(dict(mode="chart",chart=index,series=series,operation=op,matchedRows=hits,displayed=text))
        cells[token]=text
        return text

    range_repairs = []
    arithmetic_repairs = []
    rendered_texts = [""] * (len(sections)+1)

    def narrative(value, ref=None, index=None):
        require(isinstance(value, str), "Expected narrative text")
        value = re.sub(r"\{\{chart:(\d{1,2}):(first|last|(?:arg|count)?(?:min|max)(?:Delta)?):(\d{1,2})\}\}",chart_value,value)
        require("{{chart:" not in value,"Use {{chart:1:countminDelta:1}} or {{chart:1:argminDelta:1}}")
        def substitute(match):
            name = match[1]
            require(name in values, f"Unknown metric {name}")
            used_metrics.add(name)
            return values[name]
        def local_ref():
            require(isinstance(ref, str) and re.fullmatch(r"(?:result:)?r_[a-f0-9]{20}", ref),
                    "Set tableRef on the section or report for local numeric bindings")
            return ref.removeprefix("result:")

        def column(frame, field):
            if field.isascii() and field.isdigit():
                require(len(field) <= 4 and 1 <= int(field) <= frame.width, "Invalid 1-based column")
                return frame.columns[int(field)-1]
            require(field in frame.columns, "Use an exact field or 1-based column")
            return field

        def statistic(match):
            op, field, dimension = match.groups()
            require((dimension is not None) == op.startswith("arg"),
                    "Use {{stat:argmax:2:1}} for labels at a maximum or {{stat:max:2}} for the value")
            name = local_ref()
            key = (name, op, field, dimension)
            if key in cells:
                return cells[key]
            require(len(values) + len(cells) < 48, "Use at most 48 report metrics")
            frame = read("result:" + name)
            require(1 <= frame.height <= 2000, "Use 1 to 2000 rows for statistics")
            requested_field = field
            field = column(frame, field)
            if plan and index and requested_field.isascii() and requested_field.isdigit():
                view = plan["sections"][index-1]
                if view.get("ref") == name and view.get("fields"):
                    require(field in view["fields"],
                            f"Section {index}: {match[0]} selects SQL field {field} outside the display. "
                            f"Use a field name from {str(view['fields'][:8])[:220]} or explicitly name a different measure.")
            series = frame[field]
            if not series.dtype.is_numeric():
                require(plan is not None and all(isinstance(bound_number(v), Decimal) for v in series.drop_nulls()),
                        f"Use an exact numeric field or 1-based column for statistics. "
                        f"Check {match[0]} against {name}, field {field}")
            indices = {"first": [0], "last": [-1], "delta": [0, -1]}.get(op)
            raw = [series[i] for i in indices] if indices else series.drop_nulls().to_list()
            require(raw and all(v is not None and Decimal(str(v)).is_finite() for v in raw),
                    "Statistic needs finite values. Check missing endpoints or handle nulls in SQL")
            numbers = [Decimal(str(v)) for v in raw]
            if op in ("countmin", "countmax", "min", "max", "argmin", "argmax", "min2", "max2", "argmin2", "argmax2"):
                operation = op.removeprefix("arg").removeprefix("count")
                ranked = sorted(set(numbers), reverse=operation.startswith("max"))
                position = int(operation.endswith("2"))
                require(position < len(ranked), "Second rank needs at least two distinct non-null values")
                extreme = ranked[position]
                ties = numbers.count(extreme)
                if ties > 1:
                    tied[name, operation, field] = dict(resultTable=name, operation=operation,
                                                        field=field, rows=ties)
            if dimension is not None:
                label_field = column(frame, dimension)
                hits = [i for i,v in enumerate(series) if v is not None and Decimal(str(v)) == extreme]
                labels = [frame[label_field][i] for i in hits]
                require(all(v is not None and str(v).strip() and "{" not in str(v) and "}" not in str(v)
                            and not isinstance(v, (dict, list, bytes)) for v in labels),
                        "Use nonempty scalar labels without template braces")
                text = ", ".join(dict.fromkeys(map(str, labels)))
                require(len(text) <= 1000, "Too many tied labels. Summarize ties in SQL")
                label_bindings.add(key)
                cells[key] = text
                bindings.append(dict(mode="stat", resultTable=name, field=field, operation=op,
                                     labelField=label_field, matchedRows=[i+1 for i in hits], displayed=text))
                return text
            with localcontext() as ctx:
                ctx.prec = 768
                number = {"first": lambda: numbers[0], "last": lambda: numbers[-1],
                          "countmin": lambda: Decimal(ties), "countmax": lambda: Decimal(ties),
                          "min": lambda: extreme, "max": lambda: extreme,
                          "min2": lambda: extreme, "max2": lambda: extreme,
                          "sum": lambda: sum(numbers), "delta": lambda: numbers[-1] - numbers[0]}[op]()
            cells[key] = format(number, ",f")
            bindings.append(dict(mode="stat", resultTable=name, field=field, operation=op,
                                 rows=frame.height, displayed=cells[key]))
            return cells[key]

        def scalar_range(match):
            # A range over one preaggregated column collapses to the same value.
            # Only repair an explicit pair with verified SQL provenance and distinct endpoints.
            name = local_ref()
            pairs = tables._results().get(name, {}).get("extremaPairs", [])
            if not pairs:
                return match[0]
            frame = read("result:" + name)
            if frame.height != 1:
                return match[0]
            target = column(frame, match[1])
            for low, high in pairs:
                if target not in (low, high) or not all(
                        k in frame.columns and frame[k].dtype.is_numeric() for k in (low, high)):
                    continue
                a, b = frame[0, low], frame[0, high]
                if a is None or b is None or not a < b:
                    continue
                i, j = frame.columns.index(low)+1, frame.columns.index(high)+1
                range_repairs.append(dict(textSection=index, resultTable=name, fields=[low, high]))
                return "{{cell:1:" + str(i) + "}}" + match[2] + "{{cell:1:" + str(j) + "}}"
            return match[0]

        def lookup(match):
            name, field, key, expected = match.groups()
            token = match[0]
            if token in cells:
                return cells[token]
            require(len(values) + len(cells) < 48, "Use at most 48 report metrics")
            frame = read("result:" + name)
            require(frame.height <= 2000 and key in frame.columns and field in frame.columns,
                    "Lookup requires exact column names on a registered table of at most 2000 rows")
            positions = [i for i, v in enumerate(frame[key]) if isinstance(v, str) and v == expected]
            require(len(positions) == 1,
                    f"Lookup {key} must match exactly one string key. Use metrics.where for composite or typed keys.")
            pos = positions[0]
            raw = frame[pos, field]
            if plan and isinstance(raw, str) and re.fullmatch(r"[0-9]{4}-[0-9]{2}-[0-9]{2}", raw):
                from datetime import date
                date.fromisoformat(raw)
                cells[token] = raw
                label_bindings.add(token)
                bindings.append(dict(mode="lookup", resultTable=name, field=field, where={key:expected},
                                     row=pos+1, displayed=raw))
                return raw
            number = bound_number(raw)
            require(type(number) in (int, float, Decimal) and Decimal(str(number)).is_finite(),
                    f"Lookup {field} requires a finite numeric measure")
            cells[token] = format(Decimal(str(number)), ",f")
            bindings.append(dict(mode="lookup", resultTable=name, field=field, where={key:expected},
                                 row=pos+1, displayed=cells[token]))
            return cells[token]

        value = re.sub(r"\{\{lookup:(r_[a-f0-9]{20}):([^:{}]{1,128}):([^=:{}]{1,128})=([^:{}\r\n]{1,128})\}\}",
                       lookup, value)
        require("{{lookup:" not in value, "Use {{lookup:resultTable:measure:dimension=value}}")
        def exact_cell(match):
            ref, row, field = match.groups()
            row = int(row)
            require(len(values) + len(cells) < 48 or match[0] in cells, "Use at most 48 report metrics")
            if match[0] not in cells:
                frame = read("result:" + ref)
                column_index = frame.columns.index(column(frame, field))
                require(1 <= row <= frame.height <= 2000,
                        f"Cell outside registered result: {match[0]} in "
                        f"{'summary' if index == 0 else 'sourceNote' if index is None else f'section {index}'}. "
                        f"{ref} has {frame.height} SQL rows (1-based). Display totals are not SQL rows.")
                raw = frame[row-1, column_index]
                # Bind clock times as literal labels, never as numeric measures.
                if plan and isinstance(raw,str) and re.fullmatch(r"(?:[01][0-9]|2[0-3]):[0-5][0-9](?::[0-5][0-9](?:\.[0-9]{1,6})?)?",raw):
                    cells[match[0]] = raw
                    label_bindings.add(match[0])
                    bindings.append(dict(mode="cell",resultTable=ref,row=row,field=frame.columns[column_index],displayed=raw))
                    return raw
                number = bound_number(raw)
                require(type(number) in (int, float, Decimal) and Decimal(str(number)).is_finite(),
                        f"Cell must contain a finite number. Section {index}, {ref}, row {row}, "
                        f"field {frame.columns[column_index]}, type {type(number).__name__}. "
                        "Check the selected row or use a table for text. Do not substitute zero for missing data.")
                cells[match[0]] = format(Decimal(str(number)), ",f")
                bindings.append(dict(mode="cell", resultTable=ref, row=row, field=frame.columns[column_index],
                                     displayed=cells[match[0]]))
            return cells[match[0]]
        value = re.sub(r"\{\{stat:min:([^:{}]{1,128})\}\}(\s*(?:[-–—~～至]|to)\s*)\{\{stat:max:\1\}\}",
                       scalar_range, value)
        value = re.sub(report_spec.STAT_PATTERN, statistic, value)
        require("{{stat:" not in value, "Use {{stat:min:2}} or {{stat:argmin:2:1}} for labels")
        value = re.sub(r"\{\{cell:(\d{1,4}):([^:{}]{1,128})\}\}",
                       lambda m: "{{cell:" + local_ref() + ":" + m[1] + ":" + m[2] + "}}", value)
        # In a standalone same-field equation the model can accidentally repeat
        # the first cell on the RHS. Derive that value from the two bound cells.
        def repeated_operand(match):
            before = value[:match.start()].rstrip()
            after = value[match.end():].lstrip()
            if ((before and before[-1] in "+−-*/×÷=") or (after and after[0] in "+−-*/×÷=")):
                return match[0]
            parts = list(re.finditer(r"\{\{cell:(r_[a-f0-9]{20}):(\d{1,4}):([^:{}]{1,128})\}\}", match[0]))
            left, right = [exact_cell(m) for m in parts[:2]]
            with localcontext() as ctx:
                ctx.prec = 768
                a, b = (Decimal(v.replace(",", "")) for v in (left, right))
                result = format(a+b if match[4]=="+" else a-b, ",f")
            if result != left:
                repair = dict(textSection=index, resultTable=match[1], rows=[int(match[2]), int(match[5])],
                              field=match[3], operation=match[4], displayed=result)
                arithmetic_repairs.append(repair)
                bindings.append(dict(mode="arithmetic", **repair))
            return left + match[4] + right + "=" + result

        value = re.sub(r"\{\{cell:(r_[a-f0-9]{20}):(\d{1,4}):([^:{}]{1,128})\}\}\s*([+−-])\s*"
                       r"\{\{cell:\1:(\d{1,4}):\3\}\}\s*=\s*\{\{cell:\1:\2:\3\}\}",
                       repeated_operand, value)
        value = re.sub(r"\{\{cell:(r_[a-f0-9]{20}):(\d{1,4}):([^:{}]{1,128})\}\}", exact_cell, value)
        require("{{cell:" not in value, "Malformed cell placeholder")
        text = re.sub(r"\{\{metric:([\w-]+)\}\}", substitute, value)
        require("{{metric:" not in text, "Malformed metric placeholder")
        if index is not None:
            rendered_texts[index] = text
        result = prose(text)
        if index == 0 and result:
            from .report import _summary_html
            return f'<p class="report-summary">{_summary_html(text)}</p>'
        return result

    def grouped_charts(items, section):
        for item in items:
            if isinstance(item, dict) and isinstance(item.get("options"), dict):
                opts = item["options"]
                unit = opts.get("unit")
                y = item.get("y")
                if unit == "%" and opts.get("format") in ("percent", "fraction"):
                    item = dict(item, options={k:v for k, v in opts.items() if k != "unit"})
                # Accept an ordered list. Only interpret slash shorthand for a
                # standalone percentage alongside another series, never e.g. km/h.
                units = unit
                if isinstance(unit, str) and isinstance(y, list) and len(y) > 1:
                    parts = re.split(r"\s+/\s+", unit.strip())
                    if len(parts) > 1 and "%" in parts:
                        units = parts
                if isinstance(units, list):
                    require(isinstance(y, list) and len(y) == len(units) and y
                            and all(isinstance(u, str) and label(u) for u in units)
                            and opts.get("format", "number") == "number"
                            and not {"data","columns","unitField"} & set(item),
                            "Supply one options.unit per y in order, without shared percentage format")
                    for u in dict.fromkeys(units):
                        fields = [k for k, v in zip(y, units) if v == u]
                        yield dict(item, y=fields, options=dict(opts, unit=u)), None
                    continue
            if not isinstance(item, dict) or "unitField" not in item:
                yield item, None
                continue
            ref = item.get("tableRef", section.get("tableRef", spec.get("tableRef")))
            key = item["unitField"]
            opts = item.get("options", {})
            require(isinstance(ref, str) and re.fullmatch(r"r_[a-f0-9]{20}", ref)
                    and label(key) and {"x","y"} <= set(item) and not {"data","columns"} & set(item)
                    and isinstance(opts, dict) and not {"unit","format"} & set(opts),
                    "Use a resultTable, x,y and unitField without a shared unit or format")
            frame = read("result:" + ref)
            require(key in frame.columns and 1 <= frame.height <= 2000, "Check unitField and row count")
            units = frame[key].to_list()
            require(all(isinstance(v, str) and v.strip() for v in units), "Expected a unit on every row")
            for unit in dict.fromkeys(units):
                chart = dict(item, options=dict(opts, unit=unit))
                del chart["unitField"]
                yield chart, (key, unit, frame.filter(frame[key] == unit))

    for pos, section in enumerate(sections, 1):
        unknown = set(section)-{"title","conclusion","charts","tableRef"}
        require(not unknown, f"Section {pos}: unknown keys {str(sorted(unknown))[:120]}. Use title, conclusion (plain text), charts, tableRef.")
        require(label(section.get("title")), f"Section {pos}: supply a nonempty title up to 120 characters")
        conclusion = section.get("conclusion", "")
        if isinstance(conclusion, str) and re.search(r"\d", re.sub(r"\{\{[^{}]*\}\}", "", conclusion)):
            literal_sections.append(pos)
        heading = escape(section["title"])
        links.append(f'<a href="#s{pos}">{pos:02} · {heading}</a>')
        first_chart = len(models)
        figures = []
        items = section.get("charts", [])
        require(isinstance(items,list) and len(models)+len(items)<=12, "Use up to 12 charts per report")
        require(items or (plan and "rows" in plan["sections"][pos-1]) or (isinstance(section.get("conclusion"),str) and section["conclusion"].strip()),
                f"Empty section {pos}")
        for j, (item, group) in enumerate(grouped_charts(items, section), 1):
            require(len(models) < 12, "Use up to 12 charts including separate units")
            require(isinstance(item,dict) and not set(item)-{"chartType","title","x","y","tableRef","options","data","columns","row","intent"},
                    f"Check section {pos} chart {j} keys")
            chart = dict(item,theme=theme)
            intent = chart.pop("intent","auto")
            require(intent in REPORT_INTENTS,
                    "Invalid chart intent")
            projection = None
            if "columns" in chart:
                ref = chart.pop("tableRef",section.get("tableRef",spec.get("tableRef")))
                columns = chart.pop("columns")
                require(isinstance(ref,str) and re.fullmatch(r"r_[a-f0-9]{20}",ref)
                        and not set(chart) & {"x","y","data"}, "Use a registered resultTable with columns only")
                require(isinstance(columns,list) and 1 <= len(columns) <= 32
                        and all(isinstance(k,str) and label(k) for k in columns)
                        and len(set(columns)) == len(columns), "Use 1–32 distinct column names")
                frame = read("result:" + ref)
                row = chart.pop("row", 1 if frame.height == 1 else None)
                require(type(row) is int and 1 <= row <= frame.height <= 2000,
                        "For columns on multiple rows specify row (1-based) within the registered result")
                available = [k for k in frame.columns if frame[row-1,k] is not None and
                             (frame.schema[k].is_numeric() or
                              (k in columns and isinstance(bound_number(frame[row-1,k]), Decimal)))]
                require(all(k in available for k in columns),
                        f"Use numeric columns from the selected result row. Section {pos}, row {row}, "
                        f"available fields {str(available[:12])[:200]}. Reuse the tableRef and choose a non-null row.")
                chart["data"] = dict(categories=columns, series=[dict(name=section["title"],
                                      data=[bound_number(frame[row-1,k]) for k in columns])])
                projection = dict(mode="table", tableRef="result:" + ref, row=row, columns=columns)
            elif "data" in chart:
                require(not set(chart) & {"x", "y", "tableRef"}, f"Section {pos} chart {j}: choose data or field bindings")
            else:
                ref = chart.pop("tableRef",section.get("tableRef",spec.get("tableRef")))
                chart["data"] = dict(tableRef=ref,x=chart.pop("x",None),y=chart.pop("y",None))
            try:
                reader = read if group is None else lambda _: group[2]
                model, source = prepare(chart,reader=reader,report_intent=intent)
                if plan and source.get("categorySuffix"):
                    plan["repairs"].append(dict(section=pos,action="duplicate bar labels: [#n] denotes projected row"))
                if group is not None:
                    source.update(unitField=group[0], unit=group[1])
            except AnalysisError as exc:
                raise ValueError(f"Section {pos} chart {j}: verify tableRef in analysis_catalog and source snapshot") from exc
            except ValueError as exc:
                raise ValueError(f"Section {pos} chart {j}: {exc}") from exc
            i = len(models)
            model["intent"] = intent
            if (len(model["values"]) > 1 or (projection and len(projection.get("columns", [])) > 1)) and not (
                    model["options"].get("unit") or model["options"].get("format") in ("fraction", "percent")):
                units_unknown.append(i+1)
            if (plan and len(model["values"])==1 and not model["options"].get("unit")
                    and model["options"].get("format") in (None,"number")
                    and report_spec.mixed_annotations(model["categories"]) and i+1 not in units_unknown):
                units_unknown.append(i+1)
            if plan:
                labels = plan["sections"][pos-1].get("labels", {})
                if labels:
                    if projection:
                        model["categories"] = [labels.get(k, k) for k in model["categories"]]
                    elif source.get("y"):
                        aliases = {k: labels.get(k, k) for k in source["y"]}
                        if len(source["y"]) > 1 and len(model["names"]) == 1:
                            aliases[model["names"][0]] = " / ".join(aliases.values())
                        model["names"] = [aliases.get(k, k) for k in model["names"]]
                        model["options"] = dict(model["options"])
                        for option in ("roles", "colors"):
                            if option in model["options"]:
                                model["options"][option] = {aliases.get(k, k): v for k, v in model["options"][option].items()}
            models.append(model)
            bindings.append(projection or source)
            name = escape(model["title"] or " / ".join(model["names"]))
            unit = "%" if model["options"].get("format") in ("percent","fraction") else model["options"].get("unit","")
            caption = escape(unit)
            height = max(300, 85 + min(24,len(model["categories"]))*27) if model["kind"]=="horizontal_bar" else 300
            figures.append(f'<figure class="kind-{model["kind"]}"><figcaption>{name}<small>{caption}</small></figcaption><div class="plot" style="height:{height}px" id="chart-{i}"></div>'
                           f'<footer><output id="validation-{i}">正在绘制</output> · {len(model["categories"])} 个观测</footer>'
                           f'<details id="values-{i}"><summary>查看原始数值</summary><div class="scroll" id="rows-{i}"></div></details></figure>')
            checks.extend([dict(action="chart",selector=f"#chart-{i} canvas"),
                           dict(action="text",selector=f"#validation-{i}",value="数据绑定已核对")])
        if plan:
            plan["sections"][pos-1]["charts"] = list(range(first_chart,len(models)))
        if len(conflicts) < 4 and pos in literal_sections:
            conflicts.extend(rank_conflicts(conclusion, models[first_chart:], pos))
        wide = len(figures)!=1 or (len(models[-1]["categories"])>12 or len(models[-1]["names"])>3)
        text = narrative(section.get("conclusion",""), section.get("tableRef", spec.get("tableRef")), pos)
        if plan and text and not figures and plan["sections"][pos-1]["kind"] in ("risk","text","narrative"):
            kind = plan["sections"][pos-1]["kind"]
            text = text.replace("\n", "<br>")
            text = f'<aside class="commentary {kind}" data-evidence="commentary">{text}</aside>'
        width = "wide" if wide else "compact"
        if layout:
            blocks.append(layout["section"].substitute(width=width, index=pos, number=f"{pos:02}",
                          heading=heading, conclusion=text, figures="".join(figures)))
        else:
            blocks.append(f'<section class="{width}" id="s{pos}"><h2><span>{pos:02}</span> {heading}</h2>'
                          + text + '<div class="grid">' + "".join(figures) + '</div></section>')
    if plan and models:
        # Keep section IDs and model indices stable for bindings, navigation and repairs.
        def detail(i):
            item = plan["sections"][i]
            return not item["charts"] and item["kind"] in ("table", "ledger", "reconcile", "kpi")
        order = sorted(range(len(blocks)), key=detail)
        blocks = [blocks[i].replace(f"<span>{i+1:02}</span>", f"<span>{n:02}</span>", 1)
                  for n, i in enumerate(order, 1)]
        links = [links[i].replace(f">{i+1:02} · ", f">{n:02} · ", 1) for n, i in enumerate(order, 1)]
    if not models:
        checks.extend([dict(action="click", selector=f'nav a[href="#s{len(sections)}"]'),
                       dict(action="text", selector=f"#s{len(sections)} h2 span", value=f"{len(sections):02}")])
    # The detail tables are lazy. Open before checking the corresponding table.
    for i in range(len(models)):
        if len(checks) + 2 > 40:
            break
        checks.extend([dict(action="click", selector=f"#values-{i} summary"),
                       dict(action="text", selector=f"#rows-{i} table tr:first-child", value="分类")])
    payload = json.dumps(models, ensure_ascii=False, allow_nan=False, separators=(",",":")).replace("<","\\u003c")
    require(len(payload.encode()) <= 512000, "Excess chart data. Select a smaller scope explicitly")
    note = narrative(spec.get("sourceNote",""), spec.get("tableRef"))
    footer = f'<footer class="source-note"><strong>数据来源与局限性</strong>{note}</footer>' if note else ""
    title = escape(spec["title"])
    css = (VISUAL/"multi-report.css").read_text(encoding="utf-8")
    scripts = ""
    if models:
        renderer = (VISUAL/"generate.js").read_text(encoding="utf-8")
        license_text = escape((VISUAL/"LICENSE.echarts").read_text(encoding="utf-8"))
        theme_script = financial_script() if theme == "financial-light" else ""
        scripts = f"""{charts.echarts_script()}<script type="application/json" id="models">{payload}</script>
<script>{theme_script}
const draw={renderer};
const reportModels=JSON.parse(document.getElementById("models").textContent);
const applyTheme=typeof createFinancialTheme==="function"?createFinancialTheme(reportModels):null;
reportModels.forEach((model,i)=>{{
  draw(applyTheme?financialChartView(model):model,"-"+i,applyTheme);
  const target=document.getElementById("rows-"+i);
  target.parentNode.addEventListener("toggle",()=>{{
    if(!target.parentNode.open || target.firstChild)return;
    const table=document.createElement("table");
    function row(values){{
      const tr=table.insertRow();
      values.forEach((v,j)=>{{
        const td=tr.insertCell();
        if(j && typeof v==="number" && typeof financialLabelDirection==="function" &&
           financialLabelDirection(model.names[j-1],model.options.roles?.[model.names[j-1]],model.options.semantic)){{
          td.className=v>0?"gain":v<0?"loss":"flat";
          td.textContent=(v>0?"+":"")+v;
        }}else td.textContent=v??"—";
      }});
    }}
    row(["分类",...model.names]);
    model.categories.forEach((x,k)=>row([x,...model.values.map(v=>v[k])]));
    target.append(table);
  }});
}});</script><template id="echarts-license">{license_text}</template>"""
    summary = narrative(spec.get("summary",""), spec.get("tableRef"), 0)
    if not plan:
        page = f"""<!doctype html><html lang="zh"><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>{title}</title><style>{css}</style><body class="{theme}" style="--accent:{THEMES[theme]}">
<main><header><div class="mast"><span>数据分析报告</span><span>{len(sections):02} 章节　/　{len(models):02} 图表</span></div><h1>{title}</h1></header>{summary}
<nav aria-label="章节">{"".join(links)}</nav><article>{"".join(blocks)}</article>{footer}</main>
{scripts}</body></html>""".encode()
    if plan:
        plan["metrics"] = values
        plan["metricLabels"] = {k: item["label"].strip() for k, item in spec.get("metrics", {}).items()
                                if "label" in item}
        missing = [k for k in values if report_spec.placeholder(plan["metricLabels"].get(k, k))]
        if missing:
            plan.setdefault("missingLabels", []).append(dict(metrics=missing))
        style, script = report_spec.assets(plan)
        page = layout["page"].substitute(title=title, css=css, style=style, theme=theme,
            accent=THEMES[theme], count=f"{len(sections):02}", charts=f"{len(models):02}",
            summary=summary, links="".join(links), blocks="".join(blocks), footer=footer,
            scripts=scripts, client=script).encode()
        if plan["tier"] == "quality":
            checks.insert(0,dict(action="text",selector="#spec-quality",value="检查通过"))
            checks = checks[:40]
    require(len(page)<=2097152, "Report too large. Reduce text or chart data")
    digest = hashlib.sha256(page).hexdigest()
    name = spec.get("fileName",f"report-{digest[:16]}.html")
    require(isinstance(name,str) and re.fullmatch(r"[\w-][\w. -]{0,100}\.html", name),"Use a simple .html filename")
    index = json.dumps(bindings,ensure_ascii=False,sort_keys=True).encode()
    bindings_sha = hashlib.sha256(index).hexdigest()
    manifest = publish("work","bindings-"+bindings_sha[:20]+".json",index)
    publish("work", "report-" + key + ".json", recipe)
    try:
        path = publish("output",name,page)
    except OutputConflict:
        if not plan or "fileName" not in spec:
            raise
        # Content-address the collision, not the attempt. Atomic link still
        # rejects a different payload, a symlink or a corrupt target.
        versioned = name[:-5][:80] + "-" + digest[:16] + ".html"
        path = publish("output", versioned, page)
        plan["repairs"].append(dict(action="version file", requested=name, actual=versioned))
    evidence = dict(boundNumbers=len(used_metrics)+len(cells)-len(label_bindings),
                    boundLabels=len(label_bindings), literalNumberSections=literal_sections,
                    tiedExtrema=list(tied.values()), interpretations="not verified")
    if arithmetic_repairs:
        evidence["appliedArithmeticRepairs"] = arithmetic_repairs[:8]
    if range_repairs:
        evidence["appliedRangeRepairs"] = range_repairs[:8]
    if conflicts:
        evidence.update(possibleRankConflicts=conflicts[:4],
                        check="Review these literal percentages against the indicated chart. Bind values and labels from the correct result or clarify scope.")
    if units_unknown:
        evidence.update(unconfirmedSharedAxes=units_unknown,
                        unitCheck="Confirm a common unit before comparing measures. Split incompatible columns into separate charts or supply units in y order.")
    ties = chart_ties(models)
    if ties:
        evidence.update(chartTies=ties, orderNote="1-based chart rows. Delta = row minus previous. "
                        "Check that order is meaningful before comparing. Include all ties.")
    if re.search(r"\d",re.sub(r"\{\{[^{}]*\}\}", "",spec.get("summary",""))):
        evidence["literalSummary"]=True
    if repairs and not plan:
        evidence["repairs"] = repairs
    if literal_sections or evidence.get("literalSummary"):
        ranks = chart_ranks(models)
        if ranks:
            evidence.update(chartRanks=ranks, rankKey="[raw value, tie count, first 1-based rows]. "
                            "Distinct ranks excluding nulls. Bind second lowest via {{stat:min2:2}} "
                            "and {{stat:argmin2:2:1}}, likewise max2.")
        evidence["review"] = ("Literal numbers are not proof of a mismatch. Check scope, units and definitions. "
                              "A difference alone cannot explain its cause or use. Revise unsupported claims.")
    if plan:
        table_ties = []
        for index, view in enumerate(plan["sections"], 1):
            if view["charts"] or len(view.get("rows", [])) < 3:
                continue
            for field in view["numeric"]:
                col = view["fields"].index(field)
                for tie in chart_ties([dict(values=[[row[col] for row in view["rows"]]])]):
                    tie.pop("chart")
                    tie.pop("series")
                    table_ties.append(dict(section=index, column=col+1, **tie))
                if len(table_ties) >= 6:
                    break
            if len(table_ties) >= 6:
                break
        if table_ties:
            evidence.update(tableTies=table_ties[:6], tableOrder="1-based projected rows and columns. Check row order before using adjacentDelta. Bind extreme row counts from a result column via {{stat:countmin:field}} or {{stat:countmax:field}}.")
        if plan["tier"] == "quality":
            texts = [spec.get("summary","")] + [s.get("conclusion","") for s in spec["sections"]]
            issues = interpretation_conflicts(rendered_texts, plan["sections"])
            if issues:
                evidence["possibleInterpretationConflicts"] = issues
            equations = equation_conflicts(rendered_texts)
            if equations:
                evidence["possibleEquationConflicts"] = equations
            mismatches = claim_conflicts(texts, plan["sections"])
            if mismatches:
                evidence.update(possibleValueConflicts=mismatches,
                                valueCheck="textSection 0 is summary. Check units and scope against the displayed 1-based cells; bind the verified source.")
            conflict = possible_tie_conflicts("\n".join(filter(None,texts)), ties+table_ties)
            if conflict:
                repair = tie_repair(conflict, plan["sections"])
                selected=[t for t in ties if abs(Decimal(t["value"]))==Decimal(conflict["magnitude"])
                          and t["count"]==conflict["observed"]]
                if len(selected)==1:
                    t=selected[0]
                    op=t["operation"]+("Delta" if t["kind"]=="adjacentDelta" else "")
                    def token(prefix):
                        return "{{chart:"+str(t["chart"])+":"+prefix+op+":"+str(t["series"])+"}}"
                    conflict["chartBindings"]=dict(count=token("count"),labels=token("arg"),value=token(""),
                        note="Use the same bindings in summary and conclusion. Delta labels are end rows in chart order.")
                if repair:
                    conflict["bindingSuggestion"] = repair
                evidence["possibleTieConflict"] = conflict
        if re.search(r"[\u3400-\u9fff]",spec.get("title","")):
            missing = []
            for pos, view in enumerate(plan["sections"],1):
                fields = [k for k in view.get("fields",[]) if k not in view.get("labels",{})
                          and re.fullmatch(r"[a-zA-Z][a-zA-Z0-9_]{1,63}", k)]
                if fields:
                    missing.append(dict(section=pos,tableRef=view.get("ref"),fields=fields[:12]))
            if missing:
                evidence["unlabeledFields"]=missing[:8]
        if plan.get("missingLabels"):
            evidence["missingLabels"] = plan["missingLabels"]
        evidence["reportSpec"] = dict(version=2, resourceVersion=plan["resourceVersion"], mode=plan["tier"], repairs=plan["repairs"],
                                      components=[v["kind"] for v in plan["sections"]])
    return dict(revision=key, **({"catalogDigest":catalog_digest} if catalog_digest else {}), evidence=evidence, metrics=len(values)+len(cells),path=path,sha256=digest,bytes=len(page),charts=len(models),sections=len(sections),
                chartTypes=[m["kind"] for m in models],source=dict(mode="report",bindingsFile=manifest,bindingsSha256=bindings_sha),
                validation=dict(schema="passed",render="pending"),browserSteps=checks)


if __name__ == "__main__":
    try:
        request = json.load(sys.stdin)
        if isinstance(request,dict) and "base" in request:
            request = revision(request)
            require("base" not in request, "Nested base not allowed")
        print(json.dumps(generate(request),ensure_ascii=False))
    except PreflightError as exc:
        draft = {}
        if isinstance(request,dict) and request.get("version")==2:
            raw = json.dumps(request, ensure_ascii=False, allow_nan=False, sort_keys=True, separators=(",", ":")).encode()
            if len(raw)<=1048576:
                key = hashlib.sha256(raw).hexdigest()
                try:
                    publish("work","report-"+key+".json",raw)
                    draft = dict(base=key, retry="Keep base; send changes only: [{section:1,set:{tableRef:'r_...'}}]. Use replace:true with a full section to remove invalid keys.")
                except (OSError,ValueError):
                    pass
        codes = {item["code"] for item in exc.binding_issues}
        code = next(iter(codes)) if len(codes) == 1 else "REPORT_BINDING_ERROR" if codes else "REPORT_PREFLIGHT_FAILED"
        print(json.dumps(dict(error=str(exc)[:180], code=code, issues=exc.issues, bindingIssues=exc.binding_issues, **draft,
                              query="frontend_generate_report"), ensure_ascii=False))
        sys.exit(1)
    except (ValueError, TypeError, OSError, AnalysisError, OverflowError) as exc:
        print(json.dumps(dict(code="REPORT_GENERATION_ERROR", error=str(exc)[:180] if type(exc) in (ValueError, OutputConflict) else "Check field mappings, references and paths",
                              query="frontend_generate_report")))
        sys.exit(1)
