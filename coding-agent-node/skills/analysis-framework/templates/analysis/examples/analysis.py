"""Copy the interface from this runnable example into a new business module."""

import ibis


def select_datasets(available):
    return list(available)[:1]


def analyze(datasets):
    name, frame = next(iter(datasets.items()))
    engine = ibis.duckdb.connect(enable_external_access=False, threads=2)
    try:
        count = int(engine.execute(ibis.memtable(frame.to_arrow()).count())) if frame.width else frame.height
    finally:
        engine.disconnect()
    return {
        "reportMarkdown": f"## 数据概况\n\n授权快照共 {count} 行。",
        "metrics": [{"name": "快照行数", "source": name, "value": count, "unit": "行", "scope": "本次快照"}],
        "charts": [{"data": [{"type": "bar", "x": [name], "y": [count]}],
                    "layout": {"title": "授权快照行数"}}],
        "limitations": ["示例仅统计已授权快照的行数。"],
    }
