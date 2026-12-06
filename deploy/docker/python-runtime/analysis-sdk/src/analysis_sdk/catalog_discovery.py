"""Search declarations in the already authorized catalog without reading rows."""

import json
import re

from .evidence import mapping


def tokens(text):
    return re.findall(r"[^\W_]+", text.casefold())


def bounded(value):
    return value if isinstance(value, str) and 0 < len(value) <= 160 else None


def search_catalog(context, query, offset=0):
    if not isinstance(query, str) or not 1 <= len(query) <= 128:
        raise ValueError("Invalid catalog query")
    if type(offset) is not int or not 0 <= offset <= 1000:
        raise ValueError("Invalid catalog offset")
    terms = set(tokens(query))
    matches = []
    for entry in context.list_datasets():
        if not bounded(entry.id):
            continue
        semantic = entry.semantics
        dataset = mapping(semantic.get("declarations"))
        fields = mapping(semantic.get("fields"))
        for name in (None, *dict.fromkeys((*entry.fields, *fields))):
            if name is not None and not bounded(name):
                continue
            field = mapping(fields.get(name))
            declared = dataset if name is None else (
                mapping(field.get("declaration")) if field.get("semanticStatus") == "DECLARED" else {}
            )
            label = " ".join(part for part in (entry.id, name, bounded(dataset.get("sourceDescription")),
                                               bounded(declared.get("description")), bounded(declared.get("timeScope")),
                                               bounded(declared.get("statisticKind")),
                                               bounded(declared.get("versionKind"))) if part)
            words = set(tokens(label))
            if terms and not all(any(term in word for word in words) for term in terms):
                continue
            hit = {"datasetReference": entry.id, "format": entry.format, "inputStatus": entry.status,
                   "statisticKind": bounded(declared.get("statisticKind")) or "UNKNOWN",
                   "versionKind": bounded(declared.get("versionKind")) or "UNKNOWN"}
            if name is not None:
                hit["fieldName"] = name
                physical = bounded(field.get("physicalType"))
                if physical:
                    hit["physicalType"] = physical
            for key in ("sampledAt", "timeScope", "timeStart", "timeEnd", "unit"):
                value = bounded(declared.get(key, dataset.get(key) if key == "sampledAt" else None))
                if value is not None:
                    hit[key] = value
            exact_field = name is not None and set(tokens(name)) == terms
            exact_source = name is None and set(tokens(entry.id)) == terms
            matches.append(((not (exact_field or exact_source), -len(terms & words), name is not None), hit))
    matches.sort(key=lambda result: result[0])
    page = []
    size = 0
    for _, hit in matches[offset:offset + 3]:
        increment = len(json.dumps(hit, separators=(",", ":"), ensure_ascii=False).encode()) + 1
        if size + increment > 2000:
            break
        size += increment
        page.append(hit)
    if not page and offset < len(matches):
        raise ValueError("Catalog metadata exceeds the search receipt limit")
    return {"schemaVersion": "analysis.catalog-search.v1", "status": "FOUND" if page else "NO_MATCH",
            "candidates": page, "nextOffset": offset + len(page) if offset + len(page) < len(matches) else None}
