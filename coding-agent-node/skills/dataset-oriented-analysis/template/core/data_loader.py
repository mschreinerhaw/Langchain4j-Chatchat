"""Load and verify the exact file identified by a frozen Catalog entry."""
from hashlib import file_digest
from collections import defaultdict
from datetime import date, datetime
from decimal import Decimal
import json
import math
import re


def typed(value, kind):
    if value is None or (type(value) is float and math.isnan(value)):
        return None
    if kind == "string" and isinstance(value, str):
        return value
    if kind == "boolean" and type(value) is bool:
        return value
    integer_text = isinstance(value, str) and re.fullmatch(r"[+-]?[0-9]+", value)
    if kind == "integer" and (type(value) is int or integer_text):
        return int(value)
    if kind in {"float", "decimal"} and type(value) in {int, float, str, Decimal}:
        number = Decimal(str(value))
        if number.is_nan():
            return None
        if not number.is_finite():
            raise ValueError("Non-finite number")
        converted = number if kind == "decimal" else float(number)
        if kind == "float" and not math.isfinite(converted):
            raise ValueError("Float exceeds supported range")
        return converted
    if kind == "date" and isinstance(value, str):
        return date.fromisoformat(value)
    if kind == "datetime" and isinstance(value, str):
        return datetime.fromisoformat(value)
    raise ValueError(f"Value does not match declared type {kind}")


def apply_schema(records, schema, precise=None):
    if schema and any(kind not in {"integer", "float", "decimal", "date", "datetime", "boolean", "string"}
                      for kind in schema.values()):
        raise ValueError("Unexpected declared field type")
    if not isinstance(records, list):
        if schema:
            raise ValueError("A field schema requires a tabular input")
        return records, {}
    seen = defaultdict(set)
    converted = []
    for index, record in enumerate(records):
        if not isinstance(record, dict):
            if schema:
                raise ValueError("A field schema requires object records")
            continue
        row = record.copy()
        for key, value in record.items():
            seen[key].add(type(value).__name__ if value is not None else "null")
            if key in schema:
                exact = precise[index][key] if precise is not None and schema[key] == "decimal" else value
                try:
                    row[key] = typed(exact, schema[key])
                except (ValueError, ArithmeticError):
                    raise ValueError(f"Record {index + 1}, field {key!r} has an invalid declared value") from None
        converted.append(row)
    return (converted if schema else records), {key: sorted(items) for key, items in seen.items()}


def load_with_provenance(workspace, entry):
    workspace = workspace.resolve()
    path = (workspace / entry["path"]).resolve(strict=True)
    if not path.is_relative_to(workspace) or not path.is_file():
        raise ValueError("Snapshot must be a file within the workspace")
    with path.open("rb") as handle:
        if file_digest(handle, "sha256").hexdigest() != entry["sha256"]:
            raise ValueError("Snapshot SHA-256 differs from Catalog")
    kind = entry["format"].upper()
    schema = entry.get("fieldSchema") or {}
    precise = None
    if kind in {"JSONL", "JSON_LINES", "JSON"}:
        with path.open(encoding="utf-8-sig") as handle:
            if kind == "JSON":
                content = handle.read()
                records = json.loads(content)
                if "decimal" in schema.values():
                    precise = json.loads(content, parse_float=Decimal)
            else:
                lines = [line for line in handle if line.strip()]
                records = [json.loads(line) for line in lines]
                if "decimal" in schema.values():
                    precise = [json.loads(line, parse_float=Decimal) for line in lines]
    else:
        import polars as pl
        readers = {"CSV": lambda path: pl.read_csv(path, infer_schema=False),
                   "PARQUET": pl.read_parquet, "XLSX": pl.read_excel, "EXCEL": pl.read_excel,
                   "ARROW": pl.read_ipc}
        if kind not in readers:
            raise ValueError(f"Unsupported Catalog format: {kind}")
        frame = readers[kind](path)
        if not schema:
            return frame, {"sourceDataset": entry["datasetReference"], "sourceSnapshotHash": entry["sha256"],
                           "fieldSchema": {}, "physicalTypes": {key: [str(dtype)] for key, dtype in frame.schema.items()}}
        records = frame.to_dicts()
    converted, physical = apply_schema(records, schema, precise)
    return converted, {"sourceDataset": entry["datasetReference"], "sourceSnapshotHash": entry["sha256"],
                       "fieldSchema": schema, "physicalTypes": physical}


def load_snapshot(workspace, entry):
    return load_with_provenance(workspace, entry)[0]
