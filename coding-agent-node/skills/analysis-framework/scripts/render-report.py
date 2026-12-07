"""Render a task-authored report document. Never runs the analysis program."""

import argparse
from html import escape
import json
from pathlib import Path
import sys
from tempfile import TemporaryDirectory

sys.path.insert(0, str(Path(__file__).resolve().parent))
from quarto_report import render_quarto


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("document", type=Path, help="JSON document containing title, markdown, and optional metrics and charts")
    parser.add_argument("output", type=Path, help="Destination HTML or PDF file")
    args = parser.parse_args()
    workspace = Path.cwd().resolve()
    source, output = args.document.resolve(), args.output.resolve()
    if not source.is_relative_to(workspace) or not output.is_relative_to(workspace):
        parser.error("Document and destination must be inside the task workspace")
    if output == workspace or output.relative_to(workspace).parts[0] in {"input", ".agents", ".git"}:
        parser.error("Destination must be in writable task output")
    if output.suffix not in {".html", ".pdf"}:
        parser.error("Use an .html or .pdf destination")

    document = json.loads(source.read_text(encoding="utf-8"))
    title, markdown = document["title"], document["markdown"]
    if not isinstance(title, str) or not title.strip() or not isinstance(markdown, str) or not markdown.strip():
        parser.error("title and markdown must be nonempty text")
    facets = document.get("metrics", [])
    charts = document.get("charts", [])
    if not isinstance(facets, list) or not isinstance(charts, list) or len(facets) > 24 or len(charts) > 24:
        parser.error("metrics and charts must be arrays with at most 24 entries each")
    rows = [(escape(str(card["label"])), escape(str(card["value"]))) for card in facets]
    if rows and output.suffix == ".html":
        cards = "".join(f'<div><span>{label}</span><strong>{value}</strong></div>' for label, value in rows)
        markdown = '```{=html}\n<div class="report-metrics">' + cards + "</div>\n```\n\n" + markdown
    elif rows:
        metrics = "\n".join(f"- {label}: **{value}**" for label, value in rows)
        markdown = metrics + "\n\n" + markdown

    output.parent.mkdir(parents=True, exist_ok=True)
    with TemporaryDirectory(prefix=".render-", dir=output.parent) as temporary:
        rendered, _ = render_quarto(markdown, charts, Path(temporary),
                                    "html" if output.suffix == ".html" else "typst", title=title)
        rendered.replace(output)
    print("Report rendered")


if __name__ == "__main__":
    main()
