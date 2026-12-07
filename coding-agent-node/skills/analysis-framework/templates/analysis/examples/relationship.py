"""Join two authorized in-memory snapshots with DuckDB."""

import duckdb


def select_datasets(available):
    return ["example_accounts", "example_events"]


def analyze(datasets):
    with duckdb.connect(config={"enable_external_access": False, "threads": 2}) as db:
        db.register("accounts", datasets["example_accounts"].to_arrow())
        db.register("events", datasets["example_events"].to_arrow())
        rows = db.sql("""
            SELECT group_name, count(events.account_id)
            FROM accounts LEFT JOIN events USING (account_id)
            GROUP BY group_name ORDER BY group_name
        """).fetchall()
    groups, counts = zip(*rows)
    return {
        "reportMarkdown": "## 分组事件\n\n统计快照中每个账户组的匹配事件。\n\n"
                          "| 账户组 | 事件数 |\n| --- | ---: |\n"
                          + "\n".join(f"| {group} | {count} |" for group, count in rows),
        "metrics": [{"name": "已匹配事件", "source": "example_events", "value": sum(counts),
                     "unit": "条", "scope": "本次快照关联结果"}],
        "charts": [{"data": [{"type": "bar", "x": groups, "y": counts}], "layout": {"title": "各组事件数"}}],
        "limitations": ["关联仅覆盖两个授权快照的键。"],
    }
