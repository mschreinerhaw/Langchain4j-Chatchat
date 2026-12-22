"""Render one data-only dashboard specification inside the authorized analysis worker."""
import hashlib
import json
import os
import re
import stat
import sys
from pathlib import Path
from tempfile import TemporaryDirectory
from typing import Literal

from pydantic import BaseModel, ConfigDict, Field, ValidationError, model_validator

from . import Report, charts
from .report import THEMES


class Fields(BaseModel):
    model_config = ConfigDict(extra="forbid", strict=True, allow_inf_nan=False, str_max_length=4096)


class Series(Fields):
    type: Literal["line", "bar", "area", "stacked_bar", "combo"]
    y: str | list[str] = Field(min_length=1)
    title: str = ""


class LiveMetric(Fields):
    label: str
    field: str
    op: Literal["sum", "mean", "min", "max", "count"]
    digits: int = Field(default=2, ge=0, le=6)
    unit: str = ""


class Aggregate(LiveMetric):
    scope: Literal["all", "visible"]


class Metric(Fields):
    label: str
    value: float | int | str
    unit: str = ""
    format: Literal["percent"] | None = None

    @model_validator(mode="after")
    def validate_percent(self):
        if self.format and isinstance(self.value, str):
            raise ValueError("percent requires a numeric ratio")
        return self


class Figure(Fields):
    type: Literal["bar", "line", "area", "pie", "scatter"]
    x: str
    y: str


class Section(Fields):
    title: str = Field(min_length=1)
    markdown: str = ""
    rows: list[dict[str, int | float | str | bool | None]] = Field(default_factory=list, max_length=200)
    chart: Figure | None = None

    def append_to(self, page):
        import pandas as pd

        page.section(self.title)
        if self.markdown:
            page.markdown(self.markdown)
        if not self.rows:
            if self.chart or not self.markdown:
                raise ValueError("Section needs markdown or rows; charts require rows")
            return
        keys = self.rows[0].keys()
        if not 1 <= len(keys) <= 32 or any(row.keys() != keys for row in self.rows):
            raise ValueError("Section rows require consistent fields (1 to 32)")
        frame = pd.DataFrame(self.rows, dtype=object)
        if not self.chart:
            page.table(frame)
            return
        c = self.chart
        if not {c.x, c.y}.issubset(keys):
            raise ValueError("Section chart fields must exist in its own rows")
        numeric = (c.x, c.y) if c.type == "scatter" else (c.y,)
        if any(type(row[k]) not in (int, float) for row in self.rows for k in numeric):
            raise ValueError("Use numeric y values and numeric scatter x values")
        page.add(getattr(charts, c.type)(frame, c.x, c.y))


class Dashboard(Fields):
    title: str = Field(min_length=1)
    subtitle: str = ""
    theme: str = "professional"
    summary: str = ""
    sections: list[Section] = Field(default_factory=list, max_length=12)
    metrics: list[Metric] = Field(default_factory=list, max_length=24)
    liveMetrics: list[LiveMetric] = Field(default_factory=list, max_length=24)
    aggregates: list[Aggregate] = Field(default_factory=list, max_length=24)
    fileName: str | None = Field(default=None, max_length=96)
    x: str
    filters: list[str] = Field(default_factory=list, max_length=8)
    charts: list[Series] = Field(min_length=1, max_length=12)
    columns: int = Field(default=2, ge=1, le=4)
    tabs: bool = True
    rows: list[dict[str, int | float | str | bool | None]] = Field(min_length=1, max_length=5000)

    def report(self):
        import pandas as pd

        if self.fileName is not None and not re.fullmatch(r"[\w-][\w. -]*\.html", self.fileName):
            raise ValueError("fileName must be a plain HTML filename")
        if self.theme not in THEMES:
            raise ValueError("Unsupported theme")
        fields = self.rows[0].keys()
        if len(fields) > 64 or any(row.keys() != fields for row in self.rows):
            raise ValueError("Use consistent row fields (up to 64), with null for missing observations")
        if not {self.x, *self.filters}.issubset(fields):
            raise ValueError("x and filters must be row fields")
        frame = pd.DataFrame(self.rows, dtype=object)
        builders = {name: getattr(charts, name) for name in ("line", "area", "bar", "stacked_bar")}
        parts = []
        for item in self.charts:
            keys = [item.y] if isinstance(item.y, str) else item.y
            if not set(keys).issubset(fields) or len(keys) > 16:
                raise ValueError("y must reference 1 to 16 row fields")
            if any(row[k] is not None and type(row[k]) not in (int, float) for row in self.rows for k in keys):
                raise ValueError("y values must be numbers or null")
            if item.type == "combo":
                if len(set(keys)) != 2 or len(keys) != 2:
                    raise ValueError("combo requires y=[bar field, line field]")
                parts.append(charts.combo(frame, self.x, *keys, title=item.title))
            else:
                parts.append(builders[item.type](frame, self.x, keys, item.title))
        page = Report(self.title, self.theme, self.subtitle)
        if self.metrics:
            page.metrics([m.model_dump() for m in self.metrics])
        if self.summary:
            page.summary(self.summary)
        page.dashboard(frame, self.x, parts, self.filters, self.columns, self.tabs,
                              live_metrics=[m.model_dump() for m in self.aggregates + self.liveMetrics])
        for section in self.sections:
            section.append_to(page)
        return page


def read_regular(directory, name, limit):
    fd = os.open(name, os.O_RDONLY | os.O_NONBLOCK | os.O_NOFOLLOW, dir_fd=directory)
    with os.fdopen(fd, "rb") as stream:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_nlink != 1 or info.st_size > limit:
            raise ValueError("Expected a bounded, single-link regular file")
        data = stream.read(limit + 1)
        if len(data) != info.st_size:
            raise ValueError("File changed while reading")
        return data


def render(spec):
    if not isinstance(spec, dict):
        raise ValueError("Expected a dashboard object")
    flags = os.O_RDONLY | os.O_NOFOLLOW | os.O_DIRECTORY
    source = {"mode": "inline"}
    if "rowsFile" in spec:
        path = spec["rowsFile"]
        if "rows" in spec or not isinstance(path, str) or not re.fullmatch(
                r"(?:work|output/result)/[\w-][\w. -]{0,126}\.json", path):
            raise ValueError("Choose inline rows or one JSON file in work/ or output/result/")
        # Open each directory separately. O_NOFOLLOW on the final file alone
        # would still allow symlinks in the intermediate path.
        parts = path.split("/")
        folder = os.open(parts[0], flags)
        try:
            for part in parts[1:-1]:
                parent = folder
                folder = os.open(part, flags, dir_fd=parent)
                os.close(parent)
            data = read_regular(folder, parts[-1], 1048576)
        finally:
            os.close(folder)
        spec = dict(spec)
        spec.pop("rowsFile")
        digest = hashlib.sha256(data).hexdigest()
        if spec.pop("rowsSha256", digest) != digest:
            raise ValueError("Dataset revision changed; check runtime_python_status")
        source = dict(mode="file", rowsFile=path, rowsSha256=digest)
        records = json.loads(data)
        if "rowsKey" in spec:
            key = spec.pop("rowsKey")
            if not isinstance(records, dict) or not isinstance(key, str) or key not in records:
                raise ValueError("rowsKey must be a top-level array field")
            source["rowsKey"] = key
            records = records[key]
        if not isinstance(records, list):
            keys = [k[:64] for k, v in records.items() if isinstance(v, list)][:4] if isinstance(records, dict) else []
            raise ValueError(f"Expected a JSON array. Available rowsKey fields: {keys}")
        spec["rows"] = records
    config = Dashboard.model_validate(spec)
    page = config.report()
    Path("output").mkdir(exist_ok=True)
    root = os.open("output", flags)
    try:
        with TemporaryDirectory(dir=f"/proc/self/fd/{root}") as directory:
            file = page.save(Path(directory) / "report.html")
            data = file.read_bytes()
            sha = hashlib.sha256(data).hexdigest()
            name = config.fileName or f"dashboard-{sha[:16]}.html"
            try:
                os.link(file, name, dst_dir_fd=root)
            except FileExistsError:
                if read_regular(root, name, 2097152) != data:
                    raise ValueError("Output conflict; existing file unchanged") from None
        selectors = dict(chart=".board .chart", start="[data-start]", end="[data-end]",
                         reset="[data-reset]", visibleRows=".board tbody tr:not([hidden])")
        cards = config.aggregates + config.liveMetrics
        if any(getattr(m, "scope", "visible") == "visible" for m in cards):
            selectors["liveMetrics"] = "[data-scope=visible]"
        if any(getattr(m, "scope", "visible") == "all" for m in cards):
            selectors["overall"] = "[data-scope=all]"
        if config.metrics:
            selectors["fixed"] = "main > .metrics strong"
        if config.filters:
            selectors["filters"] = ["[data-column='%d']" % list(config.rows[0]).index(key)
                                    for key in config.filters]
        if config.tabs:
            selectors.update(chartsTab="[role=tab]:first-child", detailsTab="[role=tab]:last-child")
        # These values match the DOM, including the zero-based range controls.
        options = [list(dict.fromkeys(str(row[key]) for row in config.rows
                                     if str(row[key]) and len(str(row[key])) <= 48))[:6]
                   for key in config.filters]
        checks = []
        if config.filters:
            key = config.filters[0]
            value = next((row[key] for row in config.rows if isinstance(row[key], str)
                          and 0 < len(row[key]) <= 64), None)
            if value is not None:
                checks.append(dict(action="fill", selector=selectors["filters"][0], value=value))
                if all(isinstance(row[key], str) for row in config.rows):
                    count = sum(row[key] == value for row in config.rows)
                    checks.append(dict(action="text", selector=".board output", value=f"{count} / {len(config.rows)}"))
        if config.tabs:
            checks.append(dict(action="click", selector=selectors["detailsTab"]))
            checks.append(dict(action="text", selector=".board table", value=config.x[:64]))
            checks.append(dict(action="click", selector=selectors["chartsTab"]))
        if len(config.rows) > 1:
            checks.append(dict(action="click", selector=selectors["reset"]))
            checks.append(dict(action="fill", selector=selectors["start"], value=str(len(config.rows)-1)))
            checks.append(dict(action="text", selector=".board output", value=f"1 / {len(config.rows)}"))
        checks.append(dict(action="click", selector=selectors["reset"]))
        checks.append(dict(action="text", selector=".board output", value=f"{len(config.rows)} / {len(config.rows)}"))
        extra_types = [s.chart.type for s in config.sections if s.chart]
        for index in range(len(config.charts), len(config.charts) + len(extra_types)):
            checks.append(dict(action="chart", selector=f"#chart-{index} canvas"))
        return dict(path="output/" + name, source=source, sha256=sha, bytes=len(data), rows=len(config.rows),
                    charts=len(config.charts) + len(extra_types), filters=len(config.filters), tabs=config.tabs,
                    chartTypes=[item.type for item in config.charts] + extra_types,
                    liveMetrics=sum(getattr(m, "scope", "visible") == "visible" for m in cards),
                    browserSteps=checks, optionExamples=options, rangeValues=[0, len(config.rows)-1],
                    bindings=dict(axis=config.x[:64], dropdowns=[key[:64] for key in config.filters],
                                  fixed=[m.label[:64] for m in config.metrics],
                                  aggregates=[dict(label=m.label[:64], field=m.field[:64], op=m.op,
                                                   scope=getattr(m, "scope", "visible")) for m in cards]),
                    selectors=selectors)
    finally:
        os.close(root)


if __name__ == "__main__":
    try:
        print(json.dumps(render(json.load(sys.stdin))))
    except ValidationError as exc:
        first = exc.errors(include_input=False, include_context=False)[0]
        print(json.dumps({"error": first["type"], "at": first["loc"][:4]}))
        sys.exit(1)
    except (ValueError, OSError, TypeError) as exc:
        print(json.dumps({"error": str(exc)[:180] if type(exc) is ValueError else "Check dashboard inputs and paths"}))
        sys.exit(1)
