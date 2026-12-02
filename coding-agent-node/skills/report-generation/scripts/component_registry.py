"""Trusted component definitions for the composable report renderer."""
from collections.abc import Callable
import re
from typing import NamedTuple


THEMES = ("corporate-blue", "financial-research", "executive", "minimal", "dark")


class Component(NamedTuple):
    component_id: str
    component_version: str
    config_schema: str
    required_data: tuple
    optional_data: tuple
    interactions: tuple
    html_renderer: str
    print_renderer: str
    fallback: str
    selectors: Callable
    bind: Callable
    responsive: bool = True
    theme_support: tuple = THEMES


class ComponentRegistry:
    def __init__(self):
        self.components = {}

    def register(self, *components):
        for component in components:
            if component.component_id in self.components:
                raise ValueError(f"Duplicate report component: {component.component_id}")
            self.components[component.component_id] = component

    def __getitem__(self, component_id):
        try:
            return self.components[component_id]
        except KeyError:
            raise ValueError(f"Unknown report component: {component_id}") from None


def chart_points(chart):
    return [point for line in chart["series"] for point in line["points"]]


def bind_chart(chart, metric, projections):
    series = [{**line, "points": [metric(point) for point in line["points"]]}
              for line in chart["series"]]
    values = [[point["value"] for point in line["points"]] for line in series]
    ready = any(value is not None for line in values for value in line)
    if chart["kind"] == "line":
        ready = any(sum(value is not None for value in line) >= 2 for line in values)
    if chart["kind"] == "donut":
        ready = all(value is not None for value in values[0]) and any(values[0])
    if chart["kind"] == "stacked_bar":
        ready = all(value is not None for line in values for value in line)
    return {**chart, "series": series, "ready": ready}


def bind_lock_wait_graph(graph, metric, projections):
    projection = projections(graph["data_ref"], "mysql-lock-waits.v1")
    if projection is None:
        return {**graph, "ready": False, "state": "NOT_AUTHORIZED"}
    if not projection:
        return {**graph, "ready": False, "state": "VERIFIED_EMPTY"}

    def transaction_id(value):
        if not isinstance(value, str) or not re.fullmatch(r"[A-Za-z0-9_-]{1,64}", value):
            raise ValueError("LOCK_WAIT_INVALID_TRANSACTION")
        return value

    edges = {}
    for row in projection:
        if set(row) != {"blocking_transaction", "waiting_transaction", "wait_ms", "state"}:
            raise ValueError("LOCK_WAIT_INVALID_FIELDS")
        blocking = transaction_id(row["blocking_transaction"])
        waiting = transaction_id(row["waiting_transaction"])
        ms, state = row["wait_ms"], row["state"]
        if blocking == waiting or type(ms) is not int or not 0 <= ms <= 864000000:
            raise ValueError("LOCK_WAIT_INVALID_EDGE")
        if not isinstance(state, str) or state not in {"WAITING", "LOCK_WAIT"} or (blocking, waiting) in edges:
            raise ValueError("LOCK_WAIT_INVALID_STATE_OR_DUPLICATE")
        edges[blocking, waiting] = {"blocking": blocking, "waiting": waiting, "wait_ms": ms, "state": state}
    ids = sorted({transaction for edge in edges for transaction in edge})
    aliases = {transaction: f"T-{index:03}" for index, transaction in enumerate(ids, 1)}
    bound = [{**edges[blocking, waiting], "blocking": aliases[blocking], "waiting": aliases[waiting]}
             for blocking, waiting in sorted(edges)]
    return {**graph, "ready": True, "state": "VERIFIED", "edges": bound}


def builtins():
    registry = ComponentRegistry()
    for kind in ("text", "conclusion", "alert"):
        registry.register(Component(
            kind, "1.0.0", "#/$defs/narrative", ("evidence_references",), (), (),
            "narrative", "narrative", "show_limitations", lambda part: (), lambda part, metric, projections: part,
        ))
    registry.register(
        Component("metric_card", "1.0.0", "#/$defs/metric_card", ("data_ref",), (), (),
                  "metric_card", "metric_card", "show_status", lambda part: (part,), lambda part, metric, projections: metric(part)),
        Component("table", "1.0.0", "#/$defs/table", ("rows[].data_ref",), (), (),
                  "table", "table", "show_status", lambda part: part["rows"],
                  lambda part, metric, projections: {**part, "rows": [metric(row) for row in part["rows"]]}),
        Component("chart", "1.0.0", "#/$defs/chart", ("series[].points[].data_ref",), (),
                  ("tooltip", "legend", "zoom", "linked_zoom"), "chart", "chart_with_data_table",
                  "show_data_table", chart_points, bind_chart),
        Component("lock_wait_graph", "1.0.0", "#/$defs/lock_wait_graph", ("data_ref",), (),
                  ("node_details", "relations", "zoom"), "lock_wait_graph", "graph_with_edges",
                  "show_disclosure_status", lambda part: (), bind_lock_wait_graph),
    )
    return registry
