"""Standalone, offline HTML reports for the existing authorized workspace."""
from datetime import date
from decimal import Decimal
from html import escape
import json
import math
import os
import re
from pathlib import Path
from tempfile import NamedTemporaryFile

from .charts import Chart, echarts_js

ASSETS = Path(__file__).with_name("visual")
THEMES = ("professional", "financial", "dashboard", "minimal", "presentation", "print")


def _text(value):
    return escape(str(value))


_DIRECTION = re.compile(
    r"(?:(?:当日|累计|已实现|未实现|浮动|持仓|净|同比|环比|最大|最小|总)?"
    r"(?:盈亏|损益|利润|涨跌幅?|涨跌额|增减额?|增减幅度|增长额|增长率|差异[值额]?|差额|变动额|变化率)"
    r"|pnl|profit[_ ]?loss|price[_ ]?change|growth[_ ]?rate|delta|difference|diff)(?:[（(][^()（）]*[）)])?", re.I)
_NUMBER = re.compile(r"([+−-]?)([0-9]+(?:,[0-9]{3})*(?:\.[0-9]+)?)([%％]?)")


def _signed(value):
    text = str(value)
    m = _NUMBER.fullmatch(text)
    if not m:
        return text, ""
    if not re.search("[1-9]", m[2]):
        return m[2]+m[3], "flat"
    if m[1] in ("-", "−"):
        return text, "loss"
    return "+"+m[2]+m[3], "gain"


def _summary_html(text):
    # Only style adjacent metric/value pairs and explicit emphasis. Escape all input.
    pattern = r"(?P<key>"+_DIRECTION.pattern+r")(?P<sep>\s*(?:为|是|[：:])?\s*)(?P<num>"+_NUMBER.pattern+r")(?![0-9.]|[-/]\d)"
    def highlight(part):
        result, start = [], 0
        for match in re.finditer(pattern, part, re.I):
            number, tone = _signed(match["num"])
            result.extend((_text(part[start:match.start()]), _text(match["key"]+match["sep"]),
                           f'<strong class="{tone}">{_text(number)}</strong>'))
            start = match.end()
        return "".join(result)+_text(part[start:])
    return "".join(f"<strong>{highlight(t[2:-2])}</strong>" if i % 2 else highlight(t)
                   for i,t in enumerate(re.split(r"(\*\*[^*\n]+\*\*)", str(text))))


def _cell(value, direction):
    if direction:
        number, tone = _signed(value)
        if tone:
            return f'<td class="{tone}" data-raw="{_text(value)}">{_text(number)}</td>'
    return f"<td>{_text(value)}</td>"


_SHARE = re.compile(r"(.+?)\s*([（(]\s*[+−-]?[\d,.]+\s*[%％]\s*[）)])\s*")


def _metric_card(label, value, unit, attributes=""):
    # Split only a supplied percentage. Never infer a ratio from neighbouring metrics.
    match = _SHARE.fullmatch(str(value))
    number, share = match.groups() if match else (str(value), "")
    direction = bool(_DIRECTION.fullmatch(str(label).strip()))
    number, tone = _signed(number) if direction else (number, "")
    if direction and attributes:
        attributes += ' data-direction="true"'
    if direction and unit in ("%", "％") and not attributes and tone and not number.endswith(("%", "％")):
        number, unit = number+unit, ""
    suffix = f'<small>{_text(unit)}</small>' if unit else ""
    ratio = f'<em>{_text(share)}</em>' if share else ""
    return (f'<div class="card"><span>{_text(label)}</span><div class="metric-value">'
            f'<span class="metric-number"><strong class="{tone}"{attributes}>{_text(number)}</strong>'
            f'{suffix}</span>{ratio}</div></div>')


def _clean(value):
    if isinstance(value, dict):
        return {str(k): _clean(v) for k, v in value.items()}
    if isinstance(value, (tuple, list)):
        return [_clean(v) for v in value]
    if isinstance(value, date):
        return value.isoformat()
    if isinstance(value, Decimal):
        value = float(value)
    if isinstance(value, float):
        return value if math.isfinite(value) else None
    if value is None or isinstance(value, (int, str, bool)):
        return value
    if type(value).__module__.startswith("numpy"):
        return _clean(value.tolist())
    if type(value).__name__ in ("NAType", "NaTType"):
        return None
    raise TypeError(f"Unsupported chart value {type(value).__name__}")


def _asset(name):
    return (ASSETS / name).read_bytes().decode("utf-8")


class Report:
    """Compose sections in call order. No network, model calls or implicit data access."""

    def __init__(self, title, theme="professional", subtitle=""):
        if theme == "financial-light":
            theme = "financial"
        if theme not in THEMES:
            raise ValueError(f"Choose one of {THEMES}")
        self.title, self.theme, self.subtitle = title, theme, subtitle
        self._blocks = []
        self._summaries = []
        self._cards = []
        self._options = []
        self._tabs = 0

    def _append(self, block):
        self._blocks.append(block)
        return self

    def section(self, title):
        return self._append(f"<h2>{_text(title)}</h2>")

    def summary(self, text):
        self._summaries.append(f'<p class="report-summary">{_summary_html(text)}</p>')
        return self

    def notice(self, text):
        return self._append(f'<aside class="note">{_text(text)}</aside>')

    def markdown(self, text):
        from markdown_it import MarkdownIt
        parser = MarkdownIt("commonmark", {"html": False}).enable("table")
        tokens = parser.parse(text)
        for token in tokens:
            for child in token.children or ():
                if child.type == "link_open":
                    child.attrs = {}
                if child.type == "image":
                    child.type = "text"
        return self._append('<article>' + parser.renderer.render(tokens, parser.options, {}) + '</article>')

    def metrics(self, items):
        cards = []
        for item in items:
            value = item["value"]
            if item.get("format") == "percent":
                value = f"{value:.2%}"
            cards.append(_metric_card(item["label"], value, item.get("unit", "")))
        self._cards.append('<div class="metrics">' + "".join(cards) + "</div>")
        return self

    def table(self, df, title=""):
        return self._append(self._table(df, title))

    @staticmethod
    def _table(df, title=""):
        head = "".join(f"<th>{_text(c)}</th>" for c in df.columns)
        rows = []
        records = df.iter_rows() if hasattr(df, "iter_rows") else df.itertuples(index=False, name=None)
        directions = [_DIRECTION.fullmatch(str(k).strip()) for k in df.columns]
        for row in records:
            rows.append("<tr>" + "".join(_cell(v, d) for v, d in zip(row, directions)) + "</tr>")
        return (f'<article><table><caption>{_text(title)}</caption><thead><tr>{head}</tr>'
                f'</thead><tbody>{"".join(rows)}</tbody></table></article>')

    def _chart(self, chart):
        if not isinstance(chart, Chart):
            raise TypeError("Expected a charts.* component")
        index = len(self._options)
        option = dict(chart.option)
        series = option.get("series") or []
        option["_signedSeries"] = [i for i, item in enumerate(series if isinstance(series, list) else [series])
                                   if isinstance(item, dict) and _DIRECTION.fullmatch(str(item.get("name", "")).strip())]
        self._options.append(option)
        return (f'<figure><figcaption>{_text(chart.title)}</figcaption>'
                f'<div class="chart" id="chart-{index}" role="img" aria-label="{_text(chart.title)}"></div></figure>')

    def add(self, chart):
        return self._append(self._chart(chart))

    def columns(self, *charts):
        return self._append('<div class="columns">' + "".join(map(self._chart, charts)) + '</div>')

    def _panels(self, items):
        self._tabs += 1
        buttons, panels = [], []
        for i, (label, content) in enumerate(items):
            key = f"tabs-{self._tabs}-{i}"
            buttons.append(f'<button type="button" role="tab" id="{key}" aria-controls="{key}-panel" '
                           f'aria-selected="{str(i == 0).lower()}" tabindex="{0 if i == 0 else -1}">'
                           f'{_text(label)}</button>')
            panels.append(f'<div role="tabpanel" id="{key}-panel" aria-labelledby="{key}" '
                          f'tabindex="0"{" hidden" if i else ""}>{content}</div>')
        return ('<div class="tabs"><div role="tablist" aria-label="视图">' + "".join(buttons)
                + '</div>' + "".join(panels) + '</div>')

    def tabs(self, views):
        """Named tabs of independent charts or DataFrames."""
        if not views:
            raise ValueError("At least one view is required")
        return self._append(self._panels(
            (label, self._chart(value) if isinstance(value, Chart) else self._table(value))
            for label, value in views.items()))

    @staticmethod
    def _aligned(chart, labels):
        axis = chart.option.get("xAxis")
        series = chart.option.get("series")
        keys = _clean(axis.get("data")) if isinstance(axis, dict) else None
        if (not isinstance(keys, list) or axis.get("type") != "category"
                or not isinstance(series, list) or not series
                or any(s.get("type") not in ("bar", "line") or len(s.get("data", [])) != len(keys)
                       or s.get("stack") == "change" for s in series)):
            raise ValueError("Dashboard needs category line, area, bar, stacked_bar or combo charts")
        if keys == labels:
            return chart
        # Sparse charts can omit observations. Never guess among duplicate labels
        # or re-order a series. Null points preserve the original scale and gaps.
        if not keys or any(type(k) not in (str, int, float) for k in labels + keys):
            raise ValueError("Expected nonempty scalar category keys")
        positions = {key: i for i, key in enumerate(labels)}
        indices = [positions.get(k, -1) for k in keys]
        if (len(positions) != len(labels) or -1 in indices
                or any(a >= b for a, b in zip(indices, indices[1:]))):
            raise ValueError("Categories must be an unambiguous ordered subset of the dashboard axis")
        aligned = []
        for item in series:
            values = [None] * len(labels)
            for i, value in zip(indices, item["data"], strict=True):
                values[i] = value
            aligned.append(dict(item, data=values))
        return Chart(dict(chart.option, xAxis=dict(axis, data=labels), series=aligned), chart.title)

    @staticmethod
    def _live_cards(df, items):
        if not items:
            return ""
        if len(items) > 24:
            raise ValueError("At most 24 live metrics")
        cards = []
        for item in items:
            key, op = item["field"], item["op"]
            digits = item.get("digits", 2)
            if key not in df.columns or op not in ("sum", "mean", "min", "max", "count"):
                raise ValueError("Expected a known metric field and aggregation")
            if type(digits) is not int or not 0 <= digits <= 6:
                raise ValueError("Expected 0 to 6 decimal places")
            scope = item.get("scope", "visible")
            if scope not in ("all", "visible"):
                raise ValueError("Expected all or visible aggregation scope")
            values = _clean(list(df[key]))
            if any(v is not None and (type(v) not in (float, int) or
                   (type(v) is int and abs(v) > 9007199254740991)) for v in values):
                raise ValueError("Live metrics require numeric values or null within JS precision")
            attributes = (f' data-aggregate="{_text(op)}" data-field="{list(df.columns).index(key)}" '
                          f'data-scope="{scope}" data-digits="{digits}"')
            cards.append(_metric_card(item["label"], "—", item.get("unit", ""), attributes))
        return '<div class="metrics" aria-live="polite">' + "".join(cards) + '</div>'

    def dashboard(self, df, x, charts, filters=(), columns=2, tabs=True, live_metrics=()):
        """Link ordered category charts to a detail table. All df columns are included."""
        charts = list(charts)
        filters = [filters] if isinstance(filters, str) else list(filters)
        unique = df.columns.is_unique if hasattr(df.columns, "is_unique") else len(df.columns) == len(set(df.columns))
        if not charts or not len(df) or not unique or x not in df.columns:
            raise ValueError("Expected charts and a nonempty table with unique columns and x")
        if type(columns) is not int or not 1 <= columns <= 4:
            raise ValueError("Dashboard columns must be 1 to 4")
        labels = _clean(list(df[x]))
        charts = [self._aligned(chart, labels) for chart in charts]
        cards = self._live_cards(df, live_metrics)
        controls = []
        for key in filters:
            index = list(df.columns).index(key)
            controls.append(f'<label>{_text(key)}<select data-column="{index}"></select></label>')
        controls.extend(['<label>从<select data-start></select></label>',
                         '<label>至<select data-end></select></label>',
                         '<button type="button" data-reset>重置</button>',
                         '<output aria-live="polite"></output>'])
        grid = (f'<div class="board-grid" style="--cols:{columns}">'
                + "".join(map(self._chart, charts)) + '</div>')
        table = self._table(df)
        content = self._panels([("图表", grid), ("明细", table)]) if tabs else grid + table
        return self._append(f'<section class="board" data-axis="{list(df.columns).index(x)}">'
                            '<div class="controls">' + "".join(controls) + '</div>' + cards + content + '</section>')

    def render(self):
        scripts = ""
        if self._options:
            data = json.dumps(_clean(self._options), ensure_ascii=False, allow_nan=False,
                              separators=(",", ":")).replace("<", "\\u003c")
            scripts = (f'<script type="application/json" id="options">{data}</script>'
                       f'<script>{echarts_js()}</script><script>{_asset("render.js")}</script>'
                       f'<template id="echarts-license">{_text(_asset("LICENSE.echarts"))}</template>')
        elif self._tabs:
            scripts = f'<script type="application/json" id="options">[]</script><script>{_asset("render.js")}</script>'
        title = _text(self.title)
        # Keep explicitly grouped sections and interactive panels intact.
        blocks = self._blocks
        if self._options and not any(b.startswith("<h2>") for b in blocks):
            blocks = sorted(blocks, key=lambda b: b.startswith("<article><table>"))

        return ('<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">'
                '<meta name="viewport" content="width=device-width,initial-scale=1">'
                '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; '
                'style-src \'unsafe-inline\'; script-src \'unsafe-inline\'; img-src data:; '
                'base-uri \'none\'; form-action \'none\'">'
                f'<title>{title}</title><style>{_asset("report.css")}</style></head>'
                f'<body class="{self.theme}"><main><header><h1>{title}</h1>'
                f'<div>{_text(self.subtitle)}</div></header>{"".join(self._summaries)}{"".join(self._cards)}{"".join(blocks)}</main>{scripts}</body></html>')

    def save(self, path):
        path = Path(path)
        data = self.render().encode("utf-8")
        if len(data) > 2 * 1024 * 1024:
            raise ValueError("Report exceeds 2 MiB preview limit. Reduce chart points or table rows.")
        path.parent.mkdir(parents=True, exist_ok=True)
        with NamedTemporaryFile(dir=path.parent, delete=False) as temp:
            try:
                temp.write(data)
                temp.close()
                os.replace(temp.name, path)
            finally:
                Path(temp.name).unlink(missing_ok=True)
        return path


def help_text():
    from inspect import signature
    from . import charts
    methods = ("section", "summary", "metrics", "add", "columns", "table", "notice", "markdown", "tabs", "dashboard", "save")
    return "\n".join([
        "Offline HTML_JS, single file <= 2 MiB. No network. DataFrame column names, original order.",
        "from analysis_sdk import Report, charts",
        'r = Report(title, theme="dashboard")',
        'r.metrics([{"label":"Total","value":total}])',
        'r.dashboard(df, x, [charts.line(df,x,y), charts.bar(df,x,z)], filters=[category])',
        'r.save("output/report.html")',
        "Complete standalone HTML including ECharts, CSS, JS and all df columns.",
        "dashboard includes linked hover, click focus, x range selectors, category dropdowns, reset and chart/detail tabs.",
        'Optional live_metrics=[dict(label="Average",field=y,op="mean")] follows visible rows. Combo: charts.combo(df,x,bar,line).',
        "Same df/order for line, bar, area, stacked_bar or combo. tabs=False shows table below.",
        'Other layouts before save: r.add(charts.line(df,x,y)).table(df) or r.tabs({"Trend": chart, "Details": df})',
        "Custom HTML only: charts.echarts_script() includes script tags. echarts_js() is raw JS without tags.",
        "Themes: " + ", ".join(THEMES),
        "Components: " + ", ".join(name + str(signature(getattr(Report, name))).replace("self, ", "")
                                   for name in methods),
        "metrics percent expects a ratio. columns accepts charts. custom accepts JSON only.",
        *[name + str(signature(fn)) for name, fn in vars(charts).items()
          if not name.startswith("_") and callable(fn) and fn.__module__ == charts.__name__ and name != "Chart"],
    ])
