import argparse
import hashlib
import json
from pathlib import Path


def read_catalog(manifest, root, kind, query, offset, limit):
    workspace = root.resolve()
    rows = []
    for page in manifest["catalogFiles"]:
        page_kind = page.get("catalogType") or "asset"
        if kind and kind != page_kind:
            continue
        path = (workspace / page["path"]).resolve()
        if not path.is_relative_to(workspace / "input" / "data"):
            raise ValueError("Catalog page is outside the input directory")
        payload = path.read_bytes()
        if hashlib.sha256(payload).hexdigest() != page["sha256"]:
            raise ValueError(f"Catalog hash mismatch for {path.name}")
        records = json.loads(payload)
        if not isinstance(records, list) or len(records) != page["count"]:
            raise ValueError(f"Catalog page count mismatch for {path.name}")
        rows.extend(
            row for row in records
            if not query or query.casefold() in json.dumps(row, ensure_ascii=False).casefold()
        )
    end = offset + limit
    return {"rows": rows[offset:end], "total": len(rows), "nextOffset": end if end < len(rows) else None}


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description="Read verified, scoped Catalog pages")
    parser.add_argument("manifest", type=Path)
    parser.add_argument("--type", choices=("asset", "template", "workflow"))
    parser.add_argument("--query", default="")
    parser.add_argument("--offset", type=int, default=0)
    parser.add_argument("--limit", type=int, default=10)
    args = parser.parse_args()
    if args.offset < 0 or not 1 <= args.limit <= 100:
        parser.error("provide a nonnegative offset and a limit between 1 and 100")
    manifest = json.loads(args.manifest.read_text(encoding="utf-8"))
    print(json.dumps(read_catalog(manifest, Path.cwd(), args.type, args.query, args.offset, args.limit), ensure_ascii=False))
