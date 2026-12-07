"""Render prepared report content using the bundled Quarto template."""

import re
import shutil
import subprocess
from pathlib import Path
from time import monotonic


TEMPLATE = Path(__file__).resolve().parents[1] / "templates/analysis/reports/report.qmd"


def place_charts(findings, figures):
    placed = set()
    lines = []
    fence = None
    for line in findings.splitlines():
        delimiter = re.match(r"^ {0,3}(`{3,}|~{3,})(.*)$", line)
        if delimiter and fence is None:
            fence = delimiter[1]
        elif delimiter and fence and delimiter[1].startswith(fence) and not delimiter[2].strip():
            fence = None
        marker = re.fullmatch(r"<!-- chart:([0-9]{1,2}) -->[ \t]*", line) if fence is None else None
        if marker is None:
            lines.append(line)
            continue
        index = int(marker[1]) - 1
        if 0 <= index < len(figures) and index not in placed:
            placed.add(index)
            lines.extend(("", figures[index], ""))
    body = "\n".join(lines).strip()
    fallback = [figure for index, figure in enumerate(figures) if index not in placed]
    return body + ("\n\n## 图表\n\n" + "\n\n".join(fallback) if fallback else "")


def render_quarto(findings, charts, destination, output_format, *, title=None, appendix=""):
    from plotly import graph_objects as go
    from plotly.offline import get_plotlyjs

    started = monotonic()
    shutil.copyfile(TEMPLATE, destination / "report.qmd")
    figures = []
    for number, payload in enumerate(charts):
        figure = go.Figure(payload)
        if output_format == "html":
            figure.layout.width = None
            figure.layout.autosize = True
            fragment = figure.to_html(full_html=False, include_plotlyjs=False,
                                      div_id=f"business-chart-{number}", config={"responsive": True})
            figures.append("\n".join(("```{=html}", fragment, "```")))
        else:
            filename = f"chart-{number}.png"
            figure.write_image(destination / filename)
            figures.append(f"![Chart {number + 1}]({filename}){{width=90%}}")
    contents = place_charts(findings, figures) + appendix
    (destination / "_findings.md").write_text(contents + "\n", encoding="utf-8")
    for name in ("_interactive.md", "_static.md"):
        (destination / name).write_text("", encoding="utf-8")
    filename = "report.html" if output_format == "html" else "report.pdf"
    command = ["quarto", "render", "report.qmd", "--to", output_format, "--output", filename]
    if output_format == "typst":
        command.extend(("--lua-filter", str(Path(__file__).with_name("wrap-print.lua"))))
    if title:
        command.extend(("--metadata", "title=" + title))
    if figures and output_format == "html":
        from yaml import safe_dump, safe_load

        (destination / "plotly-header.html").write_text("<script>" + get_plotlyjs() + "</script>\n", encoding="utf-8")
        quarto_source = destination / "report.qmd"
        _, header, document = quarto_source.read_text(encoding="utf-8").split("---", 2)
        options = safe_load(header)
        html_options = options["format"]["html"]
        html_options["include-in-header"] = [html_options["include-in-header"], {"file": "plotly-header.html"}]
        quarto_source.write_text("---\n" + safe_dump(options, allow_unicode=True, sort_keys=False) + "---" + document, encoding="utf-8")
    subprocess.run(command, cwd=destination, check=True, timeout=90, stdout=subprocess.DEVNULL)
    return destination / filename, round((monotonic() - started) * 1000)
