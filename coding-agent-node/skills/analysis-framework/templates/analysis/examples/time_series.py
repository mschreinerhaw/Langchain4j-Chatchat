"""Aggregate an authorized snapshot by its recorded dates."""

import duckdb


def select_datasets(available):
    return ["example_events"]


def analyze(datasets):
    with duckdb.connect(config={"enable_external_access": False, "threads": 2}) as db:
        db.register("events", datasets["example_events"].to_arrow())
        rows = db.sql("SELECT day, count(*) FROM events GROUP BY day ORDER BY day").fetchall()
    days, counts = zip(*rows)
    return {
        "reportMarkdown": "## 日序列\n\n按事件日期统计已记录的事件。\n\n"
                          "| 日期 | 事件数 |\n| --- | ---: |\n"
                          + "\n".join(f"| {day} | {count} |" for day, count in rows),
        "metrics": [{"name": "观测日期数", "source": "example_events", "value": len(days),
                     "unit": "日", "scope": "本次快照"}],
        "charts": [{"data": [{"type": "scatter", "mode": "lines+markers", "x": days, "y": counts}],
                    "layout": {"title": "日事件趋势"}}],
        "limitations": ["没有观测记录的日期保持缺失。"],
    }
