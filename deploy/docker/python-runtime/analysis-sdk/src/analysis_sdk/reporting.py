"""Render a single report from results already computed by the analysis program."""
from contextlib import contextmanager
from dataclasses import dataclass
from hashlib import sha256
from html import escape
from pathlib import Path
import re
from tempfile import NamedTemporaryFile
import warnings

from jinja2 import Environment, PackageLoader, StrictUndefined, select_autoescape


@dataclass(frozen=True)
class Chart:
    path: str
    caption: str


@dataclass(frozen=True)
class Section:
    title: str
    text: str = ""
    table: object = None
    charts: tuple[Chart, ...] = ()


_templates = Environment(
    loader=PackageLoader("analysis_sdk", "report_templates"),
    autoescape=select_autoescape(("html.j2",)),
    undefined=StrictUndefined,
    trim_blocks=True,
    lstrip_blocks=True,
    keep_trailing_newline=True,
)
_templates.filters["md"] = lambda text: re.sub(
    r"([\\\x60*_{}\[\]#!|])", r"\\\1", escape(str(text), quote=False)
)


def markdown_table(frame):
    """Use pandas/tabulate while preserving delimiters, empty cells and text IDs."""
    def cell(value):
        if isinstance(value, str):
            return _templates.filters["md"](" ".join(value.splitlines()))
        return value

    values = frame.astype(object).where(frame.notna(), "")
    values = values.map(cell)
    values.columns = [cell(str(column)) for column in frame.columns]
    return values.to_markdown(index=False, disable_numparse=True)


@contextmanager
def _atomic_output(path):
    temporary = NamedTemporaryFile(dir=path.parent, prefix=".report-", suffix=".tmp", delete=False)
    temporary_path = Path(temporary.name)
    try:
        with temporary:
            yield temporary
        temporary_path.replace(path)
    finally:
        temporary_path.unlink(missing_ok=True)


def save_png(figure, path):
    """Export a Matplotlib figure using a bundled CJK font."""
    from matplotlib import font_manager
    from matplotlib.text import Text

    path = Path(path)
    if path.suffix != ".png" or not any(ax.has_data() for ax in figure.axes):
        raise ValueError("Expected a PNG path and a figure with plotted data")

    available = set(font_manager.get_font_names())
    # Some Matplotlib versions expose only the first (JP) face of the bundled TTC.
    cjk = next((name for name in ("Noto Sans CJK SC", "Noto Sans CJK JP") if name in available), None)
    if cjk is None:
        raise RuntimeError("The Python runtime is missing its bundled Noto CJK font")
    # Include tick labels even if the caller has not drawn the figure yet.
    for ax in figure.axes:
        ax.get_xticklabels()
        ax.get_yticklabels()
    for text in figure.findobj(match=Text):
        fonts = text.get_fontfamily()
        if cjk not in fonts:
            text.set_fontfamily([cjk, *fonts])
    path.parent.mkdir(parents=True, exist_ok=True)
    with _atomic_output(path) as output, warnings.catch_warnings():
        warnings.filterwarnings("error", message=r"Glyph \d+ .* missing from font")
        figure.savefig(output, format="png")
    return path


def _verified_chart(directory, chart):
    from PIL import Image

    if not re.fullmatch(r"(?:[\w-]+/)*[\w-]+\.png", chart.path, flags=re.ASCII):
        raise ValueError("Use a report-relative PNG path with letters, digits, hyphens or underscores")
    path = directory / chart.path
    if path.resolve() != path:
        raise ValueError("Chart paths must stay within the report directory without symlinks")
    with Image.open(path, formats=["PNG"]) as image:
        image.verify()
    return {"path": chart.path, "size": path.stat().st_size, "sha256": sha256(path.read_bytes()).hexdigest()}


def render_report(directory, title, sections, *, mode="MARKDOWN_PNG", allow_unavailable_charts=False):
    """Render one entry with verified PNGs. Optionally disclose and omit failed chart exports."""
    if mode not in ("MARKDOWN_PNG", "HTML_PNG", "HTML_JS"):
        raise ValueError("Unknown report output mode")
    if not title.strip():
        raise ValueError("A report title is required")
    directory = Path(directory).resolve()
    extension = "md" if mode == "MARKDOWN_PNG" else "html"
    other = "html" if extension == "md" else "md"
    if (directory / f"report.{other}").exists():
        raise ValueError("Use an empty report directory when changing formats")
    sections = tuple(sections)
    assets = {}
    unavailable = set()
    for section in sections:
        for chart in section.charts:
            if chart.path in assets or chart.path in unavailable:
                continue
            try:
                assets[chart.path] = _verified_chart(directory, chart)
            except (OSError, SyntaxError):
                if not allow_unavailable_charts:
                    raise
                unavailable.add(chart.path)
    prepared = [
        {
            "title": section.title,
            "paragraphs": [paragraph.strip() for paragraph in section.text.split("\n\n") if paragraph.strip()],
            "table": None if section.table is None else (
                markdown_table(section.table) if extension == "md"
                else section.table.to_html(index=False, escape=True, border=0, na_rep="")
            ),
            "charts": [chart for chart in section.charts if chart.path in assets],
            "unavailable_charts": [chart for chart in section.charts if chart.path in unavailable],
        }
        for section in sections
    ]
    contents = _templates.get_template(f"report.{extension}.j2").render(title=title, sections=prepared)
    directory.mkdir(parents=True, exist_ok=True)
    path = directory / f"report.{extension}"
    if path.is_symlink():
        raise ValueError("The report entry must be a regular file")
    encoded = contents.encode("utf-8")
    with _atomic_output(path) as output:
        output.write(encoded)
    receipt = {
        "mode": mode,
        "entry": path.name,
        "files": [
            {"path": path.name, "size": len(encoded), "sha256": sha256(encoded).hexdigest()},
            *assets.values(),
        ],
    }
    if unavailable:
        receipt["unavailableCharts"] = sorted(unavailable)
    return receipt
