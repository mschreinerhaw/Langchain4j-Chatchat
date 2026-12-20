"""Standalone, offline HTML reports for the existing authorized workspace."""
from datetime import date
from decimal import Decimal
from html import escape
import json
import math
import os
from pathlib import Path
from tempfile import NamedTemporaryFile

from .charts import Chart, echarts_js

ASSETS = Path(__file__).with_name("visual")
THEMES = ("professional", "financial", "dashboard", "minimal", "presentation", "print")


def _text(value):
    return escape(str(value))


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
        if theme not in THEMES:
            raise ValueError(f"Choose one of {THEMES}")
        self.title, self.theme, self.subtitle = title, theme, subtitle
        self._blocks = []
        self._options = []

    def _append(self, block):
        self._blocks.append(block)
        return self

    def section(self, title):
        return self._append(f"<h2>{_text(title)}</h2>")

    def summary(self, text):
        return self._append(f'<aside>{_text(text)}</aside>')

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
            cards.append(f'<div class="card"><span>{_text(item["label"])}</span>'
                         f'<strong>{_text(value)}</strong><small>{_text(item.get("unit", ""))}</small></div>')
        return self._append('<div class="metrics">' + "".join(cards) + "</div>")

    def table(self, df, title=""):
        head = "".join(f"<th>{_text(c)}</th>" for c in df.columns)
        rows = []
        for row in df.itertuples(index=False, name=None):
            rows.append("<tr>" + "".join(f"<td>{_text(v)}</td>" for v in row) + "</tr>")
        return self._append(f'<article><table><caption>{_text(title)}</caption><thead><tr>{head}</tr>'
                            f'</thead><tbody>{"".join(rows)}</tbody></table></article>')

    def _chart(self, chart):
        if not isinstance(chart, Chart):
            raise TypeError("Expected a charts.* component")
        index = len(self._options)
        self._options.append(chart.option)
        return (f'<figure><figcaption>{_text(chart.title)}</figcaption>'
                f'<div class="chart" id="chart-{index}" role="img" aria-label="{_text(chart.title)}"></div></figure>')

    def add(self, chart):
        return self._append(self._chart(chart))

    def columns(self, *charts):
        return self._append('<div class="columns">' + "".join(map(self._chart, charts)) + '</div>')

    def render(self):
        scripts = ""
        if self._options:
            data = json.dumps(_clean(self._options), ensure_ascii=False, allow_nan=False,
                              separators=(",", ":")).replace("<", "\\u003c")
            scripts = (f'<script type="application/json" id="options">{data}</script>'
                       f'<script>{echarts_js()}</script><script>{_asset("render.js")}</script>'
                       f'<template id="echarts-license">{_text(_asset("LICENSE.echarts"))}</template>')
        title = _text(self.title)
        return ('<!doctype html><html lang="zh-CN"><head><meta charset="utf-8">'
                '<meta name="viewport" content="width=device-width,initial-scale=1">'
                '<meta http-equiv="Content-Security-Policy" content="default-src \'none\'; '
                'style-src \'unsafe-inline\'; script-src \'unsafe-inline\'; img-src data:; '
                'base-uri \'none\'; form-action \'none\'">'
                f'<title>{title}</title><style>{_asset("report.css")}</style></head>'
                f'<body class="{self.theme}"><main><header><h1>{title}</h1>'
                f'<div>{_text(self.subtitle)}</div></header>{"".join(self._blocks)}</main>{scripts}</body></html>')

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
    methods = ("section", "summary", "metrics", "add", "columns", "table", "notice", "markdown", "save")
    return "\n".join([
        "Offline HTML_JS, single file <= 2 MiB. No network. DataFrame column names, original order.",
        "from analysis_sdk import Report, charts",
        'r = Report(title, theme="professional", subtitle="")',
        'r.metrics([{"label":"Total","value":total}]).summary(findings)',
        'r.add(charts.line(df, x, y, title)).table(df).save("output/report.html")',
        "charts.echarts_js() returns the bundled JS string for custom inline scripts.",
        "Themes: " + ", ".join(THEMES),
        "Components: " + ", ".join(name + str(signature(getattr(Report, name))).replace("self, ", "")
                                   for name in methods),
        "metrics percent expects a ratio. columns accepts charts. custom accepts JSON only.",
        *[name + str(signature(fn)) for name, fn in vars(charts).items()
          if not name.startswith("_") and callable(fn) and fn.__module__ == charts.__name__ and name != "Chart"],
    ])
