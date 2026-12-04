"""Run after installing the optional apache-hamilton==1.90.0 in a test environment."""
from decimal import Decimal
from time import perf_counter

from hamilton import driver
import polars as pl

from analysis_sdk import query
import hamilton_account_metrics as metrics

accounts = pl.DataFrame({"assets": [Decimal("12.50"), Decimal("20.00")],
                         "debt": [Decimal("5.00"), Decimal("8.00")]})
result = query("SELECT assets, debt FROM accounts", tables={"accounts": accounts})
started = perf_counter()
graph = driver.Builder().with_modules(metrics).build()
graph_ms = round((perf_counter() - started) * 1000, 2)
assert graph.execute(["total_debt"], inputs={"accounts": pl.from_arrow(result)}) == {
    "total_debt": Decimal("13.00")
}
assert graph.execute(["net_assets", "debt_ratio"], inputs={"accounts": accounts}) == {
    "net_assets": Decimal("19.50"), "debt_ratio": Decimal("0.4")
}
assert graph.execute(["debt_ratio"], inputs={"accounts": accounts.filter(pl.lit(False))}) == {
    "debt_ratio": None
}
print(f"Hamilton graph construction {graph_ms} ms; 3 executions passed")
