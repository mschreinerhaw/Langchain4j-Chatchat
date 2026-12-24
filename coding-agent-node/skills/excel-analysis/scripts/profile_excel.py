"""Profile worksheets of a delivered Excel attachment and emit JSON evidence."""

import argparse
from collections import Counter
from datetime import date, time, timedelta
from decimal import Decimal
from hashlib import file_digest
from itertools import chain, islice
import json
import os
import re
from pathlib import Path
from xml.etree.ElementTree import ParseError
from zipfile import BadZipFile, ZipFile


MAX_FILE_BYTES = 16 * 1024 * 1024
MAX_UNPACKED_BYTES = 128 * 1024 * 1024
MAX_COLUMNS = 256
SUPPORTED = {".xlsx", ".xls"}


class WorkbookError(ValueError):
    pass


def xlsx_cell(cell):
    value = cell.value
    if cell.data_type in ("f", "e"):
        return ("formula" if cell.data_type == "f" else "error", None)
    if value is None or value == "":
        return ("blank", None)
    if isinstance(value, bool):
        return ("boolean", value)
    if isinstance(value, (date, time, timedelta)):
        return ("date_or_time", value)
    if isinstance(value, (int, float)):
        return ("number", value)
    return ("text", value)


def xls_rows(book, sheet_name, first_row):
    import xlrd

    sheet = book.sheet_by_name(sheet_name)
    kinds = ("blank", "text", "number", "date_or_time", "boolean", "error", "blank")
    for index in range(first_row - 1, sheet.nrows):
        yield [(kinds[cell.ctype], cell.value) for cell in sheet.row(index)]


def header_text(cell):
    kind, value = cell
    if kind in ("blank", "formula", "error"):
        return None
    text = str(value)
    return text[:160] if text.strip() else None


class Column:
    def __init__(self, index, header):
        self.index = index
        self.header = header
        self.types = Counter()
        self.total = Decimal(0)
        self.minimum = self.maximum = None

    def add(self, cell):
        kind, value = cell
        if kind == "blank" or (kind == "text" and value == ""):
            return
        if kind == "number":
            number = Decimal(str(value))
            if not number.is_finite():
                self.types["error"] += 1
                return
            self.total += number
            self.minimum = number if self.minimum is None else min(self.minimum, number)
            self.maximum = number if self.maximum is None else max(self.maximum, number)
        self.types[kind] += 1

    def result(self, data_rows):
        numeric = None
        if count := self.types["number"]:
            numeric = {
                "count": count, "min": str(self.minimum), "max": str(self.maximum),
                "sum": str(self.total), "mean": str(self.total / count),
            }
        return {
            "column": self.index, "header": self.header, "missing": data_rows - sum(self.types.values()),
            "types": dict(self.types), "numeric": numeric,
        }


class KeyCoverage:
    """Exact counts for small complete columns. Never expose raw cell values."""

    def __init__(self):
        self.remaining = 65536
        self.columns = {}

    def add(self, index, cell):
        if index > 12:
            return
        kind, value = cell
        if kind == "blank" or value == "":
            return
        counts = self.columns.setdefault(index, Counter())
        if counts is None:
            return
        if kind not in ("text", "number") or (kind == "text" and len(value) > 128):
            self.columns[index] = None
            return
        key = (kind, value)
        if key not in counts:
            if not self.remaining:
                self.columns[index] = None
                return
            self.remaining -= 1
        counts[key] += 1

    def finish(self, profile):
        counts, self.columns = self.columns, {}
        # Column-level exclusions below preserve unrelated keys. Section changes affect every key.
        warnings = profile.get("structureWarnings", {})
        if profile["status"] != "SUCCESS" or set(warnings) - {"ambiguousHeader", "formulaExcluded"}:
            return {}
        columns = profile["columns"]
        names = Counter(c["header"] for c in columns)
        result = {}
        for col in columns[:12]:
            values = counts.get(col["column"])
            name = col["header"]
            if not values or not name or len(name) >= 160 or names[name] != 1:
                continue
            if len(col["types"]) != 1 or sum(values.values()) + col["missing"] != profile["nonEmptyRows"]:
                continue
            result[name] = values
        return result


def join_evidence(a, b, matched):
    """Exact inner equality join of indexed, nonblank cells. No materialized join."""
    rows = sum(a[k] * b[k] for k in matched)
    counts = [sum(c.values()) for c in (a, b)]
    hits = [sum(c[k] for k in matched) for c in (a, b)]
    multiples = [any(c[k] > 1 for k in matched) for c in (a, b)]
    cardinality = ":".join("N" if flag else "1" for flag in multiples) if matched else "NONE"
    # A ratio of two row counts cannot establish uniform multiplicity.
    distributions = {}
    for side, index in (("left", a), ("right", b)):
        histogram = Counter(index[k] for k in matched)
        if 1 < len(histogram) <= 5:
            distributions[side] = {str(n): histogram[n] for n in sorted(histogram)}
        elif len(histogram) > 5:
            distributions[side] = {"min": min(histogram), "max": max(histogram)}
    # Per input row, count matches on the opposite side, including zero.
    match_bins = []
    for own, other in ((a, b), (b, a)):
        bins = [0, 0, 0]
        for key, n in own.items():
            bins[min(other.get(key, 0), 2)] += n
        match_bins.append(bins)
    return dict(cardinality=cardinality, expectedJoinRows=rows,
                uniqueNonblank=[len(a) == counts[0], len(b) == counts[1]],
                matchesZeroOneMany=match_bins,
                **({"variableRowsPerKey": distributions} if distributions else {}),
                coverage=[round(hit / n, 6) for hit, n in zip(hits, counts)],
                expansion=[round(rows / n, 6) for n in counts],
                risk="HIGH" if all(multiples) else "FANOUT" if any(multiples) else "NO_MATCH" if not matched else "ONE_TO_ONE",
                semanticConfirmed=False)


def key_coverage(profiles, indexes, diagnostics):
    checks = []
    for i, left in enumerate(indexes):
        for j in range(i + 1, len(indexes)):
            right = indexes[j]
            for name, a in left.items():
                b = right.get(name)
                if not b or next(iter(a))[0] != next(iter(b))[0]:
                    continue
                if len(checks) == 8:
                    diagnostics["comparisonLimitReached"] = True
                    return checks
                matched = a.keys() & b.keys()
                def side(index, counts, other):
                    return dict(sheet=profiles[index]["sheet"], distinct=len(counts),
                                nonBlankRows=sum(counts.values()),
                                maxPerKey=max(counts.values()),
                                matchedRowsPerKey=[min(counts[k] for k in matched),
                                                   max(counts[k] for k in matched)] if matched else None,
                                unmatchedRows=sum(n for v, n in counts.items() if v not in other))
                if matched:
                    lhs = "many" if any(a[v] > 1 for v in matched) else "one"
                    rhs = "many" if any(b[v] > 1 for v in matched) else "one"
                    relation = f"{lhs}-to-{rhs}"
                else:
                    relation = "no-match"
                checks.append(dict(column=name, matchedLeftToRight=relation,
                                   left=side(i, a, b), right=side(j, b, a), join=join_evidence(a, b, matched)))
    return checks


class SheetShape:
    """Bounded metadata from the inventory pass. Never return a cell value."""
    def reset(self, position, labels, coverage=None):
        self.header = position
        self.labels = labels
        self.shared = coverage is not None
        self.keys = coverage if self.shared else KeyCoverage()
        self.rows = 0
        self.valid = (0 < len(labels) <= 16 and all(labels)
                      and len(set(labels)) == len(labels))

    def observe(self, row):
        if not self.valid:
            return
        if (not row or any(kind != "blank" for kind, _ in row[len(self.labels):])
                or not any(kind != "blank" and value != "" for kind,value in row)
                or [header_text(c) for c in row[:len(self.labels)]] == self.labels
                or any(kind in ("error","formula") for kind, _ in row)):
            self.valid = False
            return
        self.rows += 1
        if not self.shared:
            for i, cell in enumerate(row, 1):
                self.keys.add(i, cell)

    def finish(self, profile, layout):
        if not self.valid or not self.rows or profile["status"] != "SUCCESS":
            return None
        if set(layout) - {"mergedRanges"} or "possibleSummary" in profile.get("structureWarnings", {}):
            return None
        # Permit merged captions strictly above the chosen header only.
        for address in layout.get("mergedRanges", []):
            match = re.fullmatch(r"[A-Z]+(\d+):[A-Z]+(\d+)", address)
            if not match or max(map(int, match.groups())) >= self.header:
                return None
        counts = {}
        for index, values in self.keys.columns.items():
            if not values or sum(values.values()) != self.rows:
                continue
            kinds = {kind for kind, _ in values}
            if len(kinds) == 1:
                counts[str(index)] = [next(iter(kinds)), len(values)]
        if counts:
            return dict(headerRow=self.header, rows=self.rows, columns=counts)


def profile_sheet(rows, header_row, max_rows, coverage=None, shape=None):
    header = next(rows, ())
    columns = []
    data_rows = scanned_rows = 0
    truncated_columns = False
    flags = {}
    def flag(kind, row):
        entry = flags.setdefault(kind, {"count": 0, "rows": []})
        entry["count"] += 1
        if len(entry["rows"]) < 4:
            entry["rows"].append(row)
    headings = [header_text(c) for c in header]
    width = max((i for i, h in enumerate(headings, 1) if h is not None), default=0)
    if not width or None in headings[:width] or len(set(headings[:width])) != width:
        flag("ambiguousHeader", header_row)
    gap = False
    header_candidate = None

    def include_columns(row, headings=False):
        nonlocal truncated_columns
        if len(row) > MAX_COLUMNS:
            truncated_columns |= any(kind != "blank" and value != "" for kind, value in row[MAX_COLUMNS:])
        for index, (kind, value) in enumerate(row[:MAX_COLUMNS], 1):
            if kind != "blank" and value != "":
                while len(columns) < index:
                    position = len(columns)
                    name = header_text(row[position]) if headings else None
                    columns.append(Column(position + 1, name))

    include_columns(header, headings=True)
    if shape is not None:
        shape.reset(header_row, headings[:width], coverage)
    for row in islice(rows, max_rows):
        scanned_rows += 1
        if shape is not None:
            shape.observe(row)
        if all(kind == "blank" or value == "" for kind, value in row):
            gap = data_rows > 0
            continue
        position = header_row + scanned_rows
        if scanned_rows <= 12 and header_candidate is None:
            labels = [header_text(c) for c in row]
            if (len(labels) > width and len(labels) >= 2 and all(labels)
                    and all(kind == "text" for kind, _ in row) and len(labels) == len(set(labels))):
                header_candidate = position
                candidate_columns = labels[:16]
                if shape is not None:
                    shape.reset(position, labels)
        if gap:
            flag("sectionAfterBlank", position)
            gap = False
        if any(kind != "blank" for kind, value in row[width:]):
            flag("dataBeyondHeader", position)
        if width and [header_text(c) for c in row[:width]] == headings[:width]:
            flag("repeatedHeader", position)
        if any(kind == "formula" for kind, _ in row):
            flag("formulaExcluded", position)
        if any(kind == "text" and str(v).strip().casefold() in
               ("total", "subtotal", "grand total", "合计", "小计", "总计") for kind, v in row[:3]):
            flag("possibleSummary", position)
        data_rows += 1
        include_columns(row)
        for column, cell in zip(columns, row):
            column.add(cell)
            if coverage is not None:
                coverage.add(column.index, cell)

    truncated_rows = next(rows, None) is not None
    return {
        "status": "PARTIAL_SUCCESS" if truncated_rows or truncated_columns else "SUCCESS",
        **({"candidateHeaderRow": header_candidate, "candidateColumns": candidate_columns} if header_candidate is not None else {}),
        **({"structureWarnings": flags} if flags else {}),
        "headerRow": header_row, "scannedRows": scanned_rows, "nonEmptyRows": data_rows,
        "rowLimitReached": truncated_rows, "columnLimitReached": truncated_columns,
        "columns": [column.result(data_rows) for column in columns],
    }


def candidate_links(profiles, indexes, diagnostics):
    """Bounded inclusion tests on already indexed complete columns, not foreign keys."""
    ranked = []
    remaining = 250_000
    for i, left in enumerate(indexes):
        for j in range(i + 1, len(indexes)):
            for key, a in left.items():
                for other, b in indexes[j].items():
                    size = min(len(a), len(b))
                    if key == other or size < 3 or next(iter(a))[0] != next(iter(b))[0]:
                        continue
                    cost = size + len(a) + len(b)
                    if cost > remaining:
                        diagnostics["comparisonBudgetReached"] = True
                        continue
                    remaining -= cost
                    common = a.keys() & b.keys()
                    if len(common) < 3 or len(common) * 5 < size * 4:
                        continue
                    def side(idx, name, counts):
                        observed = [counts[v] for v in common]
                        return dict(sheet=profiles[idx]["sheet"], column=name, distinct=len(counts),
                                    unmatchedRows=sum(counts.values()) - sum(observed),
                                    matchedRowsPerKey=[min(observed), max(observed)])
                    link = dict(left=side(i, key, a), right=side(j, other, b), matchedDistinct=len(common),
                                join=join_evidence(a, b, common))
                    ranked.append((len(common) / size, len(common), link))
    ranked.sort(key=lambda item: item[:2], reverse=True)
    if len(ranked) > 4:
        diagnostics["omittedCandidates"] = len(ranked) - 4
    return [item[2] for item in ranked[:4]]


def layout(book, sheet, budget):
    """Bounded metadata pass on XLSX. Preserve physical coordinates for explicit reads."""
    from defusedxml.ElementTree import iterparse
    archive = book._archive
    path = sheet._worksheet_path
    size = archive.getinfo(path).file_size
    result = {}
    if sheet.sheet_state != "visible":
        result["hiddenSheet"] = True
    if size > budget[0]:
        result["layoutDeferred"] = True
        return result
    budget[0] -= size
    with archive.open(path) as stream:
        for _, node in iterparse(stream, events=("end",)):
            tag = node.tag.rsplit("}", 1)[-1]
            if tag == "mergeCell":
                key, value = "mergedRanges", node.get("ref", "")[:32]
            elif tag in ("row", "col") and node.get("hidden") in ("1", "true"):
                key = "hiddenRows" if tag == "row" else "hiddenColumns"
                value = node.get("r", "")[:10] if tag == "row" else [node.get(k, "")[:5] for k in ("min", "max")]
            else:
                node.clear()
                continue
            if len(result.setdefault(key, [])) < 6:
                result[key].append(value)
            else:
                result["layoutTruncated"] = True
            node.clear()
    return result


def workbook_profile(book, sheets, args, row_reader, formula_policy):
    result = {"sheets": sheets, "formulaPolicy": formula_policy}
    if args.list_sheets:
        # Sample the selected row directly; read-only XLSX may have no dimensions.
        headers, indexes = [], []
        layout_budget = [2 * 1024 * 1024]
        # Small workbooks only: share the header iterator, never reopen a sheet.
        quick = (getattr(args, "inspect_keys", False) and 1 <= len(sheets) <= 8
                 and args.file.stat().st_size <= 128 * 1024)
        coverage = KeyCoverage() if quick else None
        for name in sheets[:16]:
            rows = row_reader(book, name, args.header_row)
            try:
                row = next(rows, ())
                headers.append({"sheet": name, "cells": [header_text(cell) for cell in row[:32]],
                                "columnLimitReached": len(row) > 32})
                if book is not None and getattr(args, "inspect_keys", False) and formula_policy == "excluded":
                    details = layout(book, book[name], layout_budget)
                    if details:
                        headers[-1]["layout"] = details
                if quick:
                    indexes.append({})
                    if 0 < len(row) <= 32:
                        shape = SheetShape()
                        profile = profile_sheet(chain([row], rows), args.header_row, 512, coverage, shape)
                        if facts := shape.finish(profile, headers[-1].get("layout", {})):
                            headers[-1]["scan"] = facts
                        counts = coverage.finish(profile)
                        if "candidateHeaderRow" in profile:
                            headers[-1].update(candidateHeaderRow=profile["candidateHeaderRow"],
                                               candidateColumns=profile["candidateColumns"])
                        warnings = profile.get("structureWarnings")
                        if warnings:
                            headers[-1]["structureWarnings"] = warnings
                        if profile["status"] == "SUCCESS":
                            headers[-1]["nonEmptyRows"] = profile["nonEmptyRows"]
                            if not headers[-1].get("layout"):
                                indexes[-1] = counts
            finally:
                rows.close()
                if row_reader is xls_rows:
                    book.unload_sheet(name)
        links = candidate_links(headers, indexes, result)
        if links:
            result["candidateLinks"] = links
        checks = key_coverage(headers, indexes, result)
        if checks:
            result["keyCoverage"] = checks
        return dict(result, status="SUCCESS", mode="inventory", headerRow=args.header_row,
                    headerSamples=headers, unsampledSheets=sheets[16:])
    if args.all_sheets and sheets:
        profiles, indexes = [], []
        layout_budget = [2 * 1024 * 1024]
        coverage = KeyCoverage()
        for name in sheets[:16]:
            profile = profile_sheet(row_reader(book, name, args.header_row), args.header_row, args.max_rows, coverage)
            counts = coverage.finish(profile)
            if book is not None and formula_policy == "excluded":
                details = layout(book, book[name], layout_budget)
                if details:
                    profile["layout"] = details
            indexes.append({} if profile.get("layout") else counts)
            profiles.append(dict(profile, sheet=name))
            if row_reader is xls_rows:
                book.unload_sheet(name)
        partial = len(profiles) < len(sheets) or any(p["status"] != "SUCCESS" for p in profiles)
        links = candidate_links(profiles, indexes, result)
        if links:
            result["candidateLinks"] = links
        checks = key_coverage(profiles, indexes, result)
        if checks:
            result["keyCoverage"] = checks
        return dict(result, mode="workbook", profiles=profiles, skippedSheets=sheets[len(profiles):],
                    status="PARTIAL_SUCCESS" if partial else "SUCCESS")
    sheet_name = args.sheet if args.sheet is not None else next(iter(sheets), None)
    if sheet_name not in sheets:
        raise WorkbookError("Select an exact worksheet name from the sheet inventory")
    return dict(result, mode="profile", sheet=sheet_name, **profile_sheet(
        row_reader(book, sheet_name, args.header_row), args.header_row, args.max_rows
    ))


def read_xlsx(source, args, consume=workbook_profile):
    import openpyxl
    from defusedxml.common import DefusedXmlException

    if not openpyxl.DEFUSEDXML or openpyxl.LXML:
        raise WorkbookError("The XLSX reader requires the preinstalled protected XML parser")
    with ZipFile(source) as archive:
        entries = archive.infolist()
        if len(entries) > 10_000 or sum(entry.file_size for entry in entries) > MAX_UNPACKED_BYTES:
            raise WorkbookError("Workbook exceeds the XLSX archive limits")
    source.seek(0)

    def rows(book, name, first_row):
        sheet = book[name]
        # Some producers set a stale worksheet dimension. Read the actual rows.
        sheet.reset_dimensions()
        return (tuple(map(xlsx_cell, row)) for row in sheet.iter_rows(min_row=first_row))

    try:
        book = openpyxl.load_workbook(source, read_only=True, data_only=False, keep_links=False)
        try:
            return consume(book, [sheet.title for sheet in book.worksheets], args, rows, "excluded")
        finally:
            book.close()
    except DefusedXmlException as exc:
        raise WorkbookError("Workbook contains unsupported XML constructs") from exc


def read_xls(source, args, consume=workbook_profile):
    import xlrd

    try:
        book = xlrd.open_workbook(file_contents=source.read(), on_demand=True, ragged_rows=True)
        try:
            return consume(book, book.sheet_names(), args, xls_rows, "cached_values_indistinguishable")
        finally:
            book.release_resources()
    except xlrd.XLRDError as exc:
        raise WorkbookError("Could not read the legacy XLS workbook") from exc


def analyze(args):
    path = args.file
    suffix = path.suffix.lower()
    if suffix not in SUPPORTED:
        raise WorkbookError("Supported formats are .xlsx and .xls")
    with path.open("rb") as source:
        size = os.fstat(source.fileno()).st_size
        if size > MAX_FILE_BYTES:
            raise WorkbookError("Workbook exceeds the 16 MiB input limit")
        digest = file_digest(source, "sha256").hexdigest()
        if args.expect_sha256 is not None and digest != args.expect_sha256.lower():
            raise WorkbookError("Workbook SHA-256 differs from the input manifest")
        source.seek(0)
        result = read_xlsx(source, args) if suffix == ".xlsx" else read_xls(source, args)
    return dict(result, format=suffix[1:], sourceSha256=digest, sourceBytes=size)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--file", type=Path, required=True)
    parser.add_argument("--expect-sha256")
    selection = parser.add_mutually_exclusive_group()
    selection.add_argument("--sheet")
    selection.add_argument("--list-sheets", action="store_true")
    selection.add_argument("--all-sheets", action="store_true", help="Profile up to 16 sheets with shared header row and per-sheet limits")
    parser.add_argument("--header-row", type=int, default=1, help="1-based Excel row number")
    parser.add_argument("--max-rows", type=int, default=20_000)
    args = parser.parse_args()
    if not 1 <= args.header_row <= 10_000 or not 1 <= args.max_rows <= 50_000:
        parser.error("Require header-row in 1..10000 and max-rows in 1..50000")
    os.environ["OPENPYXL_LXML"] = "False"
    try:
        result = analyze(args)
    except WorkbookError as exc:
        result = {"status": "FAILED", "error": str(exc)}
    except ImportError:
        result = {"status": "FAILED", "error": "Required Excel reader is missing from the Python environment"}
    except (BadZipFile, ParseError, OSError, ValueError, KeyError, IndexError):
        result = {"status": "FAILED", "error": "Could not read the workbook in its declared format"}
    print(json.dumps(result, ensure_ascii=True, allow_nan=False))
    return 1 if result["status"] == "FAILED" else 0


if __name__ == "__main__":
    raise SystemExit(main())
