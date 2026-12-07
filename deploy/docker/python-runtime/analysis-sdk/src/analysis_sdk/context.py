from collections.abc import Mapping
from datetime import date, datetime, time
from decimal import Decimal
from hashlib import file_digest
import json
from pathlib import Path, PurePosixPath
from tempfile import NamedTemporaryFile
from typing import Annotated, Literal

import polars as pl
import pyarrow as pa
from pydantic import BaseModel, ConfigDict, Field, StringConstraints

from .engine import query
from .errors import AnalysisError

Digest = Annotated[str, StringConstraints(pattern=r"^[0-9a-f]{64}$")]


class Dataset(BaseModel):
    model_config = ConfigDict(extra="ignore", frozen=True, populate_by_name=True, strict=True)
    id: Annotated[str, StringConstraints(min_length=1)] = Field(alias="datasetReference")
    path: str
    format: Literal["JSON_LINES", "JSONL", "PARQUET", "CSV", "JSON", "ARROW", "XLSX", "EXCEL"]
    sha256: Digest
    size: int = Field(alias="bytes", ge=0)
    row_count: int = Field(alias="rowCount", ge=0)
    status: str = Field(alias="inputStatus")
    fields: tuple[str, ...] = Field(default=(), alias="observedFields", strict=False)
    context_path: str | None = Field(default=None, alias="contextPath")
    citation: str | None = Field(default=None, alias="reportCitation")
    semantics: dict[str, object] = Field(default_factory=dict)


class DeliveredFile(BaseModel):
    model_config = ConfigDict(strict=True)
    path: str
    size: int = Field(ge=0)
    sha256: Digest
    object_version: Annotated[str, StringConstraints(min_length=1)] = Field(alias="objectVersion")


def _object(pairs):
    result = {}
    for key, value in pairs:
        if key in result:
            raise ValueError(f"Duplicate JSON key: {key}")
        result[key] = value
    return result


def _reject_number(value):
    raise ValueError(f"Invalid JSON constant: {value}")


def _decode(data):
    return json.loads(data, object_pairs_hook=_object, parse_float=Decimal,
                      parse_constant=_reject_number)


def _safe_path(root, path, prefix="input"):
    parts = path.split("/")
    if parts[0] != prefix or len(parts) < 2 or any(
        part in ("", ".", "..") or any(c in part for c in ("\\", ":", "\x00"))
        for part in parts
    ):
        raise AnalysisError("SCHEMA_MISMATCH", f"Path must be relative to {prefix}/")
    candidate = root.joinpath(*parts)
    if candidate.resolve() != candidate:
        raise AnalysisError("SCHEMA_MISMATCH", "Symbolic links are outside the snapshot contract")
    return candidate


def _verify(path, size, digest):
    if not path.is_file():
        raise AnalysisError("DATASET_NOT_FOUND", f"Snapshot file unavailable: {path.name}")
    with path.open("rb") as source:
        if path.stat().st_size != size or file_digest(source, "sha256").hexdigest() != digest:
            raise AnalysisError("SCHEMA_MISMATCH", f"Snapshot integrity mismatch: {path.name}")


def _json_value(value):
    if isinstance(value, Decimal) and value.is_finite():
        return format(value, "f")
    if isinstance(value, (date, datetime, time)):
        return value.isoformat()
    raise TypeError(f"Unsupported JSON value: {type(value).__name__}")


class AnalysisContext:
    """A verified catalog and its task-local data accessors."""

    def __init__(self, root, datasets, result_schema, supply_facts, snapshot_id, files, analysis_programs=None):
        self.workspace = root
        self._datasets = datasets
        self.result_schema = result_schema
        self.supply_facts = supply_facts
        self.analysis_programs = analysis_programs
        self.snapshot_id = snapshot_id
        self._files = files

    @classmethod
    def from_task(cls, workspace="."):
        """Open the Native Cline inventory anchored by input/manifest.json."""
        return cls._open(Path(workspace).resolve(), None)

    @classmethod
    def from_manifest(cls, manifest, *, workspace="."):
        """Open a workspace-relative manifest, including standalone SDK fixtures."""
        return cls._open(Path(workspace).resolve(), str(manifest).replace("\\", "/"))

    @classmethod
    def _open(cls, root, manifest):
        try:
            files = {}
            snapshot_id = None
            transport_path = _safe_path(root, "input/manifest.json")
            if manifest is None or transport_path.exists():
                transport = _decode(transport_path.read_bytes())
                if transport["schemaVersion"] != "coding_node_input.v1":
                    raise ValueError("Unsupported transport schema")
                snapshot_id = transport["inputSnapshotVersion"]
                if not isinstance(snapshot_id, str) or not snapshot_id:
                    raise ValueError("Missing snapshot version")
                for raw in transport["files"]:
                    entry = DeliveredFile.model_validate(raw)
                    _safe_path(root, entry.path)
                    if entry.path in files or entry.object_version == "null":
                        raise ValueError("Invalid transport file identity")
                    files[entry.path] = entry
                if manifest is None:
                    matches = [name for name in files
                               if PurePosixPath(name).name == "data-supply-manifest.json"]
                    if len(matches) != 1:
                        raise ValueError("Expected a single Native data supply inventory")
                    manifest = matches[0]
                bound = files[manifest]
                _verify(_safe_path(root, manifest), bound.size, bound.sha256)
            supply = _decode(_safe_path(root, manifest).read_bytes())
            schema = supply["schemaVersion"]
            if schema == "native-data-supply-inventory.v1" and snapshot_id is None:
                raise ValueError("Native inventory requires its transport manifest")
            if schema not in ("native-data-supply-inventory.v1", "analysis-sdk-catalog.v1"):
                raise ValueError("Unsupported catalog schema")
            datasets = {}
            paths = set()
            for raw in supply["datasets"]:
                entry = Dataset.model_validate(raw)
                _safe_path(root, entry.path)
                if entry.id in datasets or entry.path in paths:
                    raise ValueError("Duplicate dataset reference or path")
                if entry.context_path:
                    _safe_path(root, entry.context_path)
                if snapshot_id is not None:
                    bound = files[entry.path]
                    if (entry.size, entry.sha256) != (bound.size, bound.sha256):
                        raise ValueError("Dataset signature differs from transport manifest")
                datasets[entry.id] = entry
                paths.add(entry.path)
            return cls(root, datasets, supply.get("resultSchema", {}),
                       supply.get("supplyFacts", {}), snapshot_id, files, supply.get("analysisPrograms"))
        except FileNotFoundError as error:
            raise AnalysisError("DATASET_NOT_FOUND", "Task data inventory unavailable") from error
        except (ValueError, KeyError, TypeError, OSError) as error:
            raise AnalysisError("SCHEMA_MISMATCH", f"Invalid task data inventory: {error}") from error

    def list_datasets(self):
        return tuple(self._datasets.values())

    def dataset(self, dataset_id):
        try:
            return self._datasets[dataset_id]
        except KeyError as error:
            raise AnalysisError("DATASET_NOT_FOUND", f"Unknown dataset: {dataset_id}") from error

    def evidence(self, dataset_id):
        entry = self.dataset(dataset_id)
        return {"datasetReference": entry.id, "sha256": entry.sha256, "rowCount": entry.row_count,
                "inputStatus": entry.status, "inputSnapshotVersion": self.snapshot_id,
                "reportCitation": entry.citation}

    def verify_snapshot(self, dataset_id):
        """Verify the catalog-bound snapshot without decoding its records."""
        entry = self.dataset(dataset_id)
        bound = self._files.get(entry.path)
        if self.snapshot_id is None or bound is None or (entry.size, entry.sha256) != (bound.size, bound.sha256):
            raise AnalysisError("EVIDENCE_UNBOUND", "Dataset has no matching task transport binding")
        _verify(_safe_path(self.workspace, entry.path), entry.size, entry.sha256)
        return entry

    def source_context(self, dataset_id):
        entry = self.dataset(dataset_id)
        if entry.context_path is None:
            return {}
        bound = self._files.get(entry.context_path)
        if bound is None:
            raise AnalysisError("DATASET_NOT_FOUND", "Source context has no transport binding")
        path = _safe_path(self.workspace, bound.path)
        _verify(path, bound.size, bound.sha256)
        return _decode(path.read_bytes())

    def load_dataset(self, dataset_id, *, schema_overrides=None, required_fields=(),
                     allow_partial=False):
        """Return a Polars frame, preserving JSON decimals and header-only schemas."""
        entry = self.dataset(dataset_id)
        if entry.status in ("FAILED", "MISSING", "UNAVAILABLE"):
            raise AnalysisError("DATASET_NOT_FOUND", f"{dataset_id}: {entry.status}")
        if entry.status == "SOURCE_INCOMPLETE" and not allow_partial:
            raise AnalysisError("DATASET_INCOMPLETE", f"{dataset_id}: {entry.status}")
        path = _safe_path(self.workspace, entry.path)
        overrides = dict(schema_overrides or {})
        try:
            _verify(path, entry.size, entry.sha256)
            if entry.size == 0 and entry.row_count == 0:
                frame = pl.DataFrame(schema={**dict.fromkeys(entry.fields, pl.Null), **overrides})
            elif entry.format in ("JSONL", "JSON_LINES", "JSON"):
                if entry.format == "JSON":
                    rows = _decode(path.read_bytes())
                    rows = [rows] if isinstance(rows, dict) else rows
                else:
                    with path.open("rb") as source:
                        rows = [_decode(line) for line in source]
                if not isinstance(rows, list) or any(not isinstance(row, dict) for row in rows):
                    raise ValueError("Expected object records")
                if rows:
                    # Polars determines available columns from the first dictionary.
                    columns = dict.fromkeys(key for row in rows for key in row)
                    first = rows[0]
                    rows[0] = dict.fromkeys(columns) | first
                    frame = pl.from_dicts(rows, schema_overrides=overrides, infer_schema_length=None)
                else:
                    frame = pl.DataFrame(schema={**dict.fromkeys(entry.fields, pl.Null), **overrides})
            elif entry.format == "CSV":
                frame = pl.read_csv(path, schema_overrides=overrides, infer_schema_length=None)
            elif entry.format == "PARQUET":
                frame = pl.read_parquet(path, parallel="none")
            elif entry.format in ("XLSX", "EXCEL"):
                frame = pl.read_excel(path, engine="openpyxl", schema_overrides=overrides)
            else:
                frame = pl.read_ipc(path)
            absent = (set(required_fields) | overrides.keys()) - set(frame.columns)
            if absent:
                raise AnalysisError("FIELD_NOT_FOUND", f"{dataset_id}: {', '.join(sorted(absent))}")
            if frame.height != entry.row_count:
                raise AnalysisError("SCHEMA_MISMATCH", f"Row count mismatch: {dataset_id}")
            return frame.cast(overrides) if overrides else frame
        except (MemoryError, pl.exceptions.PolarsError, ValueError, OSError) as error:
            code = "RESOURCE_LIMIT" if isinstance(error, MemoryError) else "SCHEMA_MISMATCH"
            raise AnalysisError(code, f"Cannot load {dataset_id}: {error}") from error

    query = staticmethod(query)

    @staticmethod
    def profile(frame):
        return {"rows": frame.height,
                "fields": [{"name": name, "type": str(dtype), "nulls": frame[name].null_count()}
                           for name, dtype in frame.schema.items()]}

    def write_result(self, data, *, path="output/result/result.json", exploration=False):
        """Write strict UTF-8 JSON atomically using the caller's delivery schema."""
        if isinstance(data, pl.DataFrame):
            data = data.to_dicts()
        elif isinstance(data, pa.Table):
            data = data.to_pylist()
        return self._write(path, lambda: json.dumps(data, default=_json_value, ensure_ascii=False,
                                                   allow_nan=False, indent=2) + "\n",
                           "RESULT_VALIDATION_ERROR", prefix="work" if exploration else "output")

    def write_report(self, title, rows, *, path="output/report/report.md", explanation=""):
        """Render a repeatable table from the same rows used for the result."""
        from html import escape
        records = rows.to_dicts() if isinstance(rows, pl.DataFrame) else rows

        def markdown_cell(value):
            text = escape(str(value)).replace("|", "&#124;")
            for character in "\\`*_[]~":
                text = text.replace(character, "\\" + character)
            return " ".join(text.splitlines())

        def render():
            if not isinstance(records, list) or not all(isinstance(row, Mapping) for row in records):
                raise TypeError("Report rows must be mappings")
            columns = dict.fromkeys(key for row in records for key in row)
            if Path(path).suffix.lower() == ".md":
                lines = [f"# {markdown_cell(title)}", "", markdown_cell(explanation), ""]
                if columns:
                    lines.append("| " + " | ".join(map(markdown_cell, columns)) + " |")
                    lines.append("| " + " | ".join("---" for _ in columns) + " |")
                    for row in records:
                        cells = (markdown_cell(row[key]) if row.get(key) is not None else "" for key in columns)
                        lines.append("| " + " | ".join(cells) + " |")
                return "\n".join(lines) + "\n"
            if Path(path).suffix.lower() != ".html":
                raise ValueError("Report path must end in .md or .html")
            headers = "".join(f"<th scope='col'>{escape(str(key))}</th>" for key in columns)
            body = "".join("<tr>" + "".join(
                f"<td>{escape(str(row[key])) if row.get(key) is not None else ''}</td>"
                for key in columns) + "</tr>" for row in records)
            return ("<!doctype html><html><head><meta charset='utf-8'><title>"
                    f"{escape(title)}</title></head><body><h1>{escape(title)}</h1>"
                    f"<p>{escape(explanation)}</p><table><thead><tr>{headers}</tr></thead>"
                    f"<tbody>{body}</tbody></table></body></html>\n")
        return self._write(path, render, "REPORT_RENDER_ERROR")

    def _write(self, name, render, error_code, *, prefix="output"):
        temporary = None
        try:
            target = _safe_path(self.workspace, name, prefix=prefix)
            target.parent.mkdir(parents=True, exist_ok=True)
            content = render()
            with NamedTemporaryFile(mode="w", encoding="utf-8", dir=target.parent,
                                    newline="\n", delete=False) as stream:
                temporary = Path(stream.name)
                stream.write(content)
            temporary.replace(target)
            return target
        except (ValueError, TypeError, OSError) as error:
            raise AnalysisError(error_code, f"Cannot write {name}: {error}") from error
        finally:
            if temporary is not None:
                temporary.unlink(missing_ok=True)
