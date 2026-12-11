"""Run offline smoke checks against the exact release-local image tags."""
import argparse
import json
from pathlib import Path
import subprocess

from assemble import APP, INFRA


def smoke(items, checks):
    result = []
    for role, executable, arguments, fragment in checks:
        image = items[role]
        completed = subprocess.run(
            ["docker", "run", "--pull", "never", "--rm", "--network", "none", "--entrypoint",
             executable, image, *arguments], text=True, stdout=subprocess.PIPE,
            stderr=subprocess.STDOUT, check=True, timeout=180,
        )
        if fragment not in completed.stdout:
            raise RuntimeError(f"Unexpected {role} output: {completed.stdout}")
        result.append({"role": role, "image": image, "output": completed.stdout.strip()})
        print(f"PASS {role} {executable}", flush=True)
    return result


CHECKS = (
    ("api", "python3", ("-c", "import sqlglot, zipfile; a=zipfile.ZipFile('/srv/app/app.jar'); "
        "assert 'BOOT-INF/classes/static/index.html' in a.namelist(); "
        "assert any('OpenCodeActivityLog' in n for n in a.namelist()); print(sqlglot.__version__)"), "30.23.0"),
    ("mcp", "docker", ("--version",), "27.5.1"),
    ("news", "java", ("-version",), 'version "17.'),
    ("gateway", "nginx", ("-t",), "test is successful"),
    ("frontend", "node", ("-e", "const fs=require('node:fs'); "
        "for(const p of ['server.mjs','worker.mjs','catalog.mjs'])require('node:assert').ok(fs.statSync(p).size); "
        "console.log('renderer entrypoints verified')"), "renderer entrypoints verified"),
    ("daemon", "dockerd", ("--version",), "27.5.1"),
    ("opensearch", "/usr/share/opensearch/bin/opensearch-plugin", ("list",), "opensearch-analysis-ik"),
    ("opencode", "/opt/runtime-os/opencode/opencode", ("--version",), "2.5.1"),
    ("opencode", "/usr/local/bin/python3", ("-I", "-B", "/opt/chatchat/verify-report-runtime.py"), ""),
    ("opencode", "sh", ("-ec", "test $(command -v python) = /usr/local/bin/python; "
        "python -c 'import pandas; assert \"42\" in pandas.DataFrame({\"x\":[42]}).to_markdown(index=False); "
        "import duckdb, jinja2, markdown, matplotlib, numpy, openpyxl, PIL, polars, pyarrow, scipy, seaborn, tabulate, xlsxwriter; "
        "import sys; print(sys.executable)'"), "/usr/local/bin/python"),
    ("native", "quarto", ("--version",), "1.11.9"),
    ("python", "/usr/local/bin/python3", ("-I", "-B", "/opt/chatchat/verify-fonts.py"), ""),
)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--roles", nargs="+", choices=list({**APP, **INFRA}))
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()
    checks = [check for check in CHECKS if args.roles is None or check[0] in args.roles]
    result = smoke({**APP, **INFRA}, checks)
    args.output.write_text(json.dumps(result, indent=2, ensure_ascii=False) + "\n", encoding="utf-8")


if __name__ == "__main__":
    main()
