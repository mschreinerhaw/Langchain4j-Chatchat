"""Render a saved result through Quarto. Rendering never calls the analysis node."""

import argparse
from html import escape
import json
from pathlib import Path
import shutil
import subprocess
from tempfile import TemporaryDirectory

from plotly import graph_objects as go


def text(value):
    escaped = escape(" ".join(str(value).splitlines())).replace("|", "&#124;")
    for char in "\\`*_[]~":
        escaped = escaped.replace(char, "\\" + char)
    return escaped


def render(project, output_format):
    result = json.loads((project / "analysis-result.json").read_text(encoding="utf-8"))
    rows = result["rows"]
    labels = [row["datasetReference"] for row in rows]
    counts = [row["records"] for row in rows]
    findings = ["## 执行摘要", "", text(result["title"]), "", f"共检查 {len(rows)} 份数据，合计 {sum(counts)} 行。",
                "", "## 数据质量", "", "| 数据集 | 行数 | 字段数 | 空值数 |", "|---|---:|---:|---:|"]
    for row in rows:
        nulls = sum(field["nulls"] for field in row["fields"])
        findings.append(f"| {text(row['datasetReference'])} | {row['records']} | {len(row['fields'])} | {nulls} |")
    findings += ["", "## 数据来源与限制", ""]
    findings += [f"- {text(item['datasetReference'])} `{item['sha256']}`" for item in result["evidence"]]
    findings += [f"- {text(item)}" for item in result["limitations"]]

    destination = project / "rendered"
    destination.mkdir(exist_ok=True)
    with TemporaryDirectory(prefix="render-", dir=destination) as temporary:
        temporary = Path(temporary)
        shutil.copy(project / "reports" / "report.qmd", temporary)
        (temporary / "_findings.md").write_text("\n".join(findings) + "\n", encoding="utf-8")
        artifact = "report.html" if output_format == "html" else "report.pdf"
        command = ["quarto", "render", "report.qmd", "--to", output_format, "--output", artifact]
        if output_format == "html":
            from plotly.offline import get_plotlyjs

            # Escape labels before inserting them into Plotly's HTML and JavaScript contexts.
            figure = go.Figure(go.Bar(x=[escape(label) for label in labels], y=counts))
            figure.update_layout(title="授权数据集记录数", yaxis_title="行数", template="plotly_white")
            chart = figure.to_html(full_html=False, include_plotlyjs=False, div_id="dataset-records", config={"responsive": True})
            (temporary / "_interactive.md").write_text("```{=html}\n" + chart + "\n```\n", encoding="utf-8")
            (temporary / "plotly-header.html").write_text("<script>" + get_plotlyjs() + "</script>\n", encoding="utf-8")
            command.extend(("--include-in-header", "plotly-header.html"))
        else:
            from matplotlib import pyplot as plt
            from matplotlib.font_manager import FontProperties

            font_file = subprocess.check_output(["fc-match", "-f", "%{file}", "Noto Sans CJK SC"], text=True)
            font = FontProperties(fname=font_file)
            plt.rcParams["svg.fonttype"] = "path"
            chart, axes = plt.subplots(figsize=(8, 4))
            axes.bar(range(len(counts)), counts)
            axes.set_title("授权数据集记录数", fontproperties=font)
            axes.set_ylabel("行数", fontproperties=font)
            axes.set_xlabel("数据集序号", fontproperties=font)
            axes.set_xticks(range(len(counts)), labels=range(1, len(counts) + 1))
            chart.savefig(temporary / "records.svg", bbox_inches="tight")
            plt.close(chart)
        # Includes are expanded before the format filter runs.
        (temporary / "_interactive.md").touch(exist_ok=True)
        (temporary / "_static.md").write_text("![授权数据集记录数](records.svg)\n" if output_format == "typst" else "",
                                              encoding="utf-8")
        subprocess.run(command, cwd=temporary, check=True, timeout=90)
        (temporary / artifact).replace(destination / artifact)
    return destination / artifact


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--to", choices=("html", "typst"), required=True)
    args = parser.parse_args()
    print(render(Path(__file__).resolve().parent, args.to))
