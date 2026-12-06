"""Replace this node with task-specific business analysis when needed."""

import ibis
import polars as pl
import pyarrow as pa


def describe_dataset(snapshot: pl.DataFrame) -> dict:
    # Ibis compiles the aggregate against the local DuckDB backend. No file or database connector is needed.
    if not snapshot.width:
        return {"records": snapshot.height, "fields": []}
    connection = ibis.duckdb.connect(threads=2, enable_external_access=False)
    try:
        arrow = pa.Table.from_arrays([column.to_arrow() for column in snapshot], names=snapshot.columns)
        table = ibis.memtable(arrow)
        aggregate = table.aggregate(**{f"field_{index}": table[name].isnull().sum()
                                      for index, name in enumerate(table.columns)})
        counts = connection.to_pyarrow(aggregate).to_pylist()[0]
        return {"records": snapshot.height, "fields": [
            {"name": name, "type": str(dtype), "nulls": counts[f"field_{index}"] or 0}
            for index, (name, dtype) in enumerate(snapshot.schema.items())
        ]}
    finally:
        connection.disconnect()
