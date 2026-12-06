"""Optional Hamilton nodes for already loaded account data."""
from decimal import Decimal

import polars as pl


def total_assets(accounts: pl.DataFrame) -> Decimal | None:
    column = accounts["assets"].drop_nulls()
    return column.sum() if len(column) else None


def total_debt(accounts: pl.DataFrame) -> Decimal | None:
    column = accounts["debt"].drop_nulls()
    return column.sum() if len(column) else None


def net_assets(total_assets: Decimal | None, total_debt: Decimal | None) -> Decimal | None:
    return total_assets - total_debt if total_assets is not None and total_debt is not None else None


def debt_ratio(total_assets: Decimal | None, total_debt: Decimal | None) -> Decimal | None:
    return total_debt / total_assets if total_assets and total_debt is not None else None
