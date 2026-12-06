"""Run in the Native analysis image with Quarto and the Python requirements lock."""

from hashlib import sha256
import json
from pathlib import Path
import shutil
import subprocess
import sys

import pytest


SKILL = Path(__file__).resolve().parents[2] / "coding-agent-node/skills/analysis-framework"


def test_exploration_checks_declared_semantic_kinds_without_reading_rows(tmp_path):
    def execute(script, *args):
        return subprocess.check_output([sys.executable, "-I", "-B", str(SKILL / script), *args],
                                       cwd=tmp_path, timeout=30)

    execute("examples/prepare_sample.py", str(tmp_path))
    manifest_path = tmp_path / "input/manifest.json"
    manifest = json.loads(manifest_path.read_bytes())
    catalog_file = manifest["files"][-1]
    catalog_path = tmp_path / catalog_file["path"]
    catalog = json.loads(catalog_path.read_bytes())
    entry = catalog["datasets"][0]
    entry["semantics"] = {"fields": {"amount": {"semanticStatus": "DECLARED", "declaration": {
        "statisticKind": "COUNTER", "versionKind": "SCHEMA"}}}}
    encoded = json.dumps(catalog).encode()
    catalog_path.write_bytes(encoded)
    catalog_file.update(size=len(encoded), sha256=sha256(encoded).hexdigest())
    manifest_path.write_text(json.dumps(manifest), encoding="utf-8")
    (tmp_path / entry["path"]).unlink()

    def check(field, *args):
        reply = json.loads(execute("scripts/explore-data.py", "--catalog", "--dataset", entry["datasetReference"],
                                   "--field", field, *args))
        assert reply == {"status": "SAVED_PRIVATE", "datasetCount": 1}
        return json.loads((tmp_path / "work/data-exploration.json").read_bytes())["semanticCheck"]

    mismatch = check("amount", "--require-statistic-kind", "GAUGE", "--require-version-kind", "DATABASE_PRODUCT")
    assert mismatch["checks"] == {
        "statisticKind": {"status": "MISMATCH", "expected": "GAUGE", "declared": "COUNTER"},
        "versionKind": {"status": "MISMATCH", "expected": "DATABASE_PRODUCT", "declared": "SCHEMA"},
    }
    assert mismatch["evidence"] == f'dataset://{entry["sha256"]}#snapshot'
    assert check("amount", "--require-statistic-kind", "COUNTER")["checks"]["statisticKind"]["status"] == "MATCH"
    assert check("region", "--require-statistic-kind", "COUNTER")["checks"]["statisticKind"]["status"] == "UNKNOWN"


@pytest.mark.skipif(not shutil.which("quarto"), reason="Requires the Native analysis Worker image")
def test_framework_starter_renders_a_saved_authorized_result(tmp_path):
    def execute(script, *args, timeout=60, isolated=False):
        flags = ["-I", "-B"] if isolated else ["-B"]
        return subprocess.check_output([sys.executable, *flags, str(script), *args], cwd=tmp_path, timeout=timeout)

    initializer = SKILL / "scripts/initialize.py"
    execute(SKILL / "examples/prepare_sample.py", str(tmp_path), isolated=True)
    context = ".agents/skills/runtime-image-03ac2345fade-analysis-framework/context"
    (tmp_path / context).parent.mkdir(parents=True)
    receipt = json.loads(execute(initializer, context, isolated=True))
    assert receipt["profiledDatasets"] == 2
    assert {Path(file["path"]).name for file in receipt["disclosed"]} == {
        "task.json", "catalog.json", "data_profile.json",
    }
    for file in receipt["disclosed"]:
        assert sha256((tmp_path / file["path"]).read_bytes()).hexdigest() == file["sha256"]
    project = tmp_path / receipt["path"]
    assert json.loads(execute(initializer, isolated=True))["status"] == "EXISTING"
    execute(project / "run.py", "--dataset", "样本账户", "--dataset", "样本事件")
    result = project / "analysis-result.json"
    original = result.read_bytes()
    rows = json.loads(original)["rows"]
    assert sum(row["records"] for row in rows) == 5
    assert [field["nulls"] for field in rows[0]["fields"]] == [0, 1]
    execute(project / "render.py", "--to", "html", timeout=120)
    execute(project / "render.py", "--to", "typst", timeout=120)
    html = (project / "rendered/report.html").read_text(encoding="utf-8")
    assert "数据来源与限制" in html and "Plotly.newPlot" in html
    assert (project / "rendered/report.pdf").read_bytes().startswith(b"%PDF-")
    assert result.read_bytes() == original


@pytest.mark.skipif(not shutil.which("quarto"), reason="Requires the Native analysis Worker image")
def test_framework_finishes_with_real_business_node_and_renderer(tmp_path):
    def operation(script, *args):
        raw = subprocess.check_output([sys.executable, "-I", "-B", str(SKILL / script), *args],
                                      cwd=tmp_path, timeout=120)
        return json.loads(raw.splitlines()[-1]) if raw.strip() else None

    subprocess.run([sys.executable, str(SKILL / "examples/prepare_sample.py"), str(tmp_path)],
                   cwd=tmp_path, check=True, timeout=20)
    starter = operation("scripts/initialize.py")
    assert operation("scripts/framework.py", "check")["snapshot"] == starter["snapshot"]
    project = tmp_path / starter["path"]
    launcher = project / "analysis.py"
    preview = json.loads(subprocess.check_output(
        [sys.executable, "-I", "-B", str(launcher), "analyze"], cwd=tmp_path, timeout=30).splitlines()[-1])
    assert preview["metricsCount"] == preview["chartsCount"] == 1
    assert preview["loadedDatasets"] == 1
    node = project / "business/analysis.py"
    assert not node.exists()
    (node.parent / "metrics.py").write_text("# A helper in a legacy analysis project\n", encoding="utf-8")
    example = (project / "examples/analysis.py").read_text(encoding="utf-8")
    node.write_text(example.replace("数据概况", "验证扩展点").replace(
        "    return list(available)[:1]", "    return list(available)").replace(
        '授权快照共 {count} 行。', '授权快照共 {count} 行，示例 SQL 使用 @@SESSION。'
        '\\n\\n<!-- chart:2 -->\\n\\n## 后续发现\\n\\n<!-- chart:1 -->'
    ).replace(
        '"layout": {"title": "授权快照行数"}}]',
        '"layout": {"title": "授权快照行数"}}, {"data": [{"type": "bar", "x": ["示例"], "y": [1]}]}]'
    ), encoding="utf-8")
    prepared = operation("scripts/framework.py", "prepare")
    assert operation("scripts/framework.py", "prepare", "--prepared", prepared["sha256"])["reused"]
    receipt = operation("scripts/framework.py", "finish", "--prepared", prepared["sha256"])
    assert receipt["execution"]["loadedDatasets"] == 2
    assert receipt["renderer"] == "Quarto" and receipt["charts"] == 2
    delivery = json.loads((tmp_path / "output/result/result.json").read_text(encoding="utf-8"))
    assert delivery["evidenceReferences"] == ["样本账户", "样本事件"]
    assert "<!-- chart:" not in delivery["reportMarkdown"]
    assert "| 快照行数 " in delivery["reportMarkdown"]
    report = (tmp_path / "output/report/report.html").read_text(encoding="utf-8")
    assert report.index("验证扩展点") < report.index('id="business-chart-1"') < report.index("后续发现")
    assert report.index("后续发现") < report.index('id="business-chart-0"') < report.index("指标明细")
    assert report.count('id="business-chart-0"') == report.count('id="business-chart-1"') == 1
    assert report.index("plotly.js v") < report.index('id="business-chart-1"')
    assert "@@SESSION" in report
    assert "<strong>E1</strong> 样本账户" in report
    node.write_text(node.read_text(encoding="utf-8").replace('"value": count', '"value": "not a number"'), encoding="utf-8")
    invalid = subprocess.run([sys.executable, "-I", "-B", str(launcher), "analyze"],
                             cwd=tmp_path, capture_output=True, check=False, timeout=30)
    diagnostic = json.loads(invalid.stdout.splitlines()[-1])
    assert invalid.returncode == 2 and diagnostic["code"] == "METRIC_NUMBER" and diagnostic["metricIndex"] == 0
    for artifact in receipt["artifacts"]:
        assert sha256((tmp_path / artifact["path"]).read_bytes()).hexdigest() == artifact["sha256"]


@pytest.mark.skipif(not shutil.which("quarto"), reason="Requires the Native analysis Worker image")
def test_framework_examples_and_evidence(tmp_path):
    def run(script, *args):
        out = subprocess.check_output([sys.executable, "-I", "-B", str(script), *args],
                                      cwd=tmp_path, timeout=120)
        return json.loads(out.splitlines()[-1]) if out.strip() else None

    run(SKILL / "examples/prepare_sample.py", str(tmp_path), "--extended")
    starter = run(SKILL / "scripts/initialize.py")
    project = tmp_path / starter["path"]
    launcher = project / "analysis.py"
    for example, value in [("analysis", 2), ("relationship", 3), ("time_series", 2), ("risk", 1)]:
        receipt = run(launcher, "analyze", "--example", example)
        assert receipt["chartsCount"] == 1
        bundle = json.loads((project / "analysis-preview.json").read_bytes())
        assert bundle["metrics"][0]["value"] == value
        assert bundle["metrics"][0]["status"] == "MEASURED_NONZERO"
        assert run(launcher, "render")["renderer"] == "Quarto"
        assert "Plotly.newPlot" in (project / "preview.html").read_text(encoding="utf-8")
    assert run(launcher, "render", "--to", "typst")["renderer"] == "Quarto"
    assert (project / "preview.pdf").read_bytes().startswith(b"%PDF-")

    (project / "business/metrics.py").write_text(
        'def analyze(datasets):\n'
        '    source = next(iter(datasets))\n'
        '    observations = [("measured", 0, "MEASURED"), ("missing", None, "MISSING"),\n'
        '                    ("failed", None, "QUERY_FAILED"), ("unsupported", None, "UNSUPPORTED"),\n'
        '                    ("inadequate", None, "INSUFFICIENT")]\n'
        '    return {"metrics": [\n'
        '        dict(name=name, value=value, status=status, source=source, unit="count", scope="current")\n'
        '        for name, value, status in observations]}\n', encoding="utf-8")
    receipt = run(launcher, "analyze")
    assert receipt["loadedDatasets"] == 4
    bundle = json.loads((project / "analysis-preview.json").read_bytes())
    metrics = bundle["metrics"]
    assert [row["status"] for row in metrics] == [
        "MEASURED_ZERO", "MISSING", "QUERY_FAILED", "UNSUPPORTED", "INSUFFICIENT"]
    assert [row["value"] for row in metrics] == [0, None, None, None, None]
    assert all(row["citation"] and row["scope"] == "current" for row in metrics)
    prepared = run(launcher, "prepare")
    with pytest.raises(subprocess.CalledProcessError):
        run(launcher, "finish", "--prepared", prepared["sha256"])
    (project / "reports/content.md").write_text("## Evidence findings", encoding="utf-8")
    assert run(launcher, "prepare", "--prepared", prepared["sha256"])["reused"]
    assert run(launcher, "finish", "--prepared", prepared["sha256"])["status"] == "SUCCEEDED"
    delivery = json.loads((tmp_path / "output/result/result.json").read_bytes())
    assert "## Evidence findings" in delivery["reportMarkdown"]
    assert "| measured | 0 |" in delivery["reportMarkdown"]
    assert "| missing | — |" in delivery["reportMarkdown"]
    report = (tmp_path / "output/report/report.html").read_text(encoding="utf-8")
    assert "<td>measured</td>" in report and "<td>missing</td>" in report
    assert "查询采样区间 未知" in report
