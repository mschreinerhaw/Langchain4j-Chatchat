"""Separate an observed threshold breach from missing measurements."""

import duckdb


def select_datasets(available):
    return ["example_events"]


def analyze(datasets):
    with duckdb.connect(config={"enable_external_access": False, "threads": 2}) as db:
        db.register("events", datasets["example_events"].to_arrow())
        measured, above = db.execute(
            "SELECT count(latency), count(*) FILTER (WHERE latency > 30) FROM events"
        ).fetchone()
    return {
        "reportMarkdown": "## 风险信号\n\n将已观测延迟与示例阈值 30 毫秒比对。",
        "metrics": [{"name": "超出阈值", "source": "example_events", "value": above if measured else None,
                     "unit": "条", "scope": "本次快照"}],
        "charts": [{"data": [{"type": "bar", "x": ["阈值内", "超出阈值"],
                              "y": [measured - above, above]}], "layout": {"title": "已观测延迟分布"}}] if measured else [],
        "limitations": ["阈值是示例假设，缺失延迟没有进入分布。"],
    }
