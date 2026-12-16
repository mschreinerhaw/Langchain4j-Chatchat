"""Generate one shared workbook or compare native JSONL and monitor task exports."""
import argparse
from datetime import datetime
import hashlib
import json
from pathlib import Path
import re


def generate(folder):
    from openpyxl import Workbook

    folder.mkdir(parents=True, exist_ok=False)
    book = Workbook(write_only=True)
    expected = {}
    for i in range(4):
        sheet = book.create_sheet(f"Q{i+1}")
        sheet.append(["id", "region", "status", "units", "price", "cost"])
        totals = [0, 0, 0]
        for j in range(12500 + i * 7):
            qty = 1 + (j * 11 + i) % 23
            price = 38 + (j * 19 + i) % 127
            cost = 12 + (j * 3 + i) % 17
            status = "void" if (j + i) % 9 == 0 else "paid"
            sheet.append([f"{i+1}-{j:05}", ("East", "West", "North", "South")[j % 4], status, qty, price, cost])
            if status == "paid":
                totals[0] += 1
                totals[1] += qty * price
                totals[2] += qty * (price - cost)
        expected[sheet.title] = totals
    book.create_sheet("说明").append(["仅供测试，金额为整数。"])
    book.save(folder / "ledger.xlsx")
    expected["总计"] = [sum(x) for x in zip(*expected.values())]
    (folder / "expected.json").write_text(json.dumps(expected, ensure_ascii=False), "utf8")
    (folder / "question.txt").write_text(
        "分析附件 ledger.xlsx。请用 Python 读取所有季度明细工作表，跳过说明页。仅统计 status 为 paid 的订单，"
        "销售额为 units 乘 price，利润为 units 乘 (price 减 cost)。用一张中文表格给出每个季度与全年合计的订单行数、"
        "销售额、利润，整数不缩写。不需要图表、文件或代码。", "utf8")


def verify(answer, expected):
    found = {}
    for line in answer.splitlines():
        cells = [cell.strip(" *\t") for cell in line.strip().strip("|").split("|")]
        if len(cells) != 4:
            continue
        name = re.sub(r"^(全年)?(合计|总计)$", "总计", cells[0])
        # Accept bilingual quarter labels only if their two ordinals agree.
        for i, ordinal in enumerate("一二三四", 1):
            if name in (f"Q{i}（第{ordinal}季度）", f"Q{i} (第{ordinal}季度)", f"第{ordinal}季度",
                        f"第{ordinal}季度 (Q{i})", f"第{ordinal}季度（Q{i}）"):
                name = f"Q{i}"
                break
        if re.match(r"^(?:Q[1-4]\s*[（(]第[一二三四]季度|第[一二三四]季度\s*[（(]Q[1-4])", name):
            raise ValueError(f"Inconsistent quarterly label: {name}")
        if name in expected:
            if name in found:
                raise ValueError(f"Duplicate result for {name}")
            found[name] = [int(x.replace(",", "")) for x in cells[1:]]
    if found != expected:
        raise ValueError(f"Unexpected quarterly table: {found}")


def instant(value):
    return datetime.fromisoformat(value.replace("Z", "+00:00"))


def compare(folder, native, exports):
    expected = json.loads((folder / "expected.json").read_bytes())
    events = [json.loads(line) for line in native.read_text("utf8").splitlines() if line.strip()]
    verify([e["part"]["text"] for e in events if e["type"] == "text"][-1], expected)
    steps = [e["part"]["tokens"] for e in events if e["type"] == "step_finish"]
    if not steps or len({e["sessionID"] for e in events if e["type"] == "step_finish"}) != 1:
        raise ValueError("Supply one native session with completed steps")
    native_input = sum(t["input"] + t["cache"]["read"] + t["cache"]["write"] for t in steps)
    print("native", dict(steps=len(steps), tools=sum(e["type"] == "tool_use" for e in events),
                         input=native_input,
                         output=sum(t["output"] for t in steps), reasoning=sum(t["reasoning"] for t in steps)))
    samples = {}
    for path in exports:
        task = json.loads(path.read_bytes())
        if task["taskId"] in samples:
            raise ValueError(f"Repeated task {path}")
        verify(path.with_suffix(".md").read_text("utf8"), expected)
        if task["outcome"]["status"] != "COMPLETED":
            raise ValueError(f"Unfinished task {path}")
        receipts = sorted(task["modelReceipts"], key=lambda r: r["startedAt"])
        if not receipts:
            raise ValueError(f"Missing model receipts for {path}")
        context = receipts[0]["requestContext"]
        elapsed = max(instant(r["finishedAt"]) for r in receipts) - min(instant(r["startedAt"]) for r in receipts)
        totals = {}
        for key in ("inputTokens", "outputTokens", "reasoningTokens"):
            counts = [r["usage"].get(key) for r in receipts]
            totals[key] = None if None in counts else sum(counts)
        for key in ("systemChars", "toolsChars", "toolResultChars", "catalogResultChars",
                    "skillsChars", "repeatedSourceReadChars", "failedReceiptChars"):
            counts = [r["requestContext"].get(key) for r in receipts]
            totals["cumulative_" + key] = None if None in counts else sum(counts)
            if key == "catalogResultChars":
                totals["peakCatalogChars"] = max((n for n in counts if n is not None), default=None)
        sample = dict(models=task["observed"]["models"], requests=len(receipts),
                              elapsedSeconds=round(elapsed.total_seconds(), 2),
                              inputVsNative=round(totals["inputTokens"] / native_input, 3)
                              if native_input and totals["inputTokens"] is not None else None,
                              tools=task["observed"]["toolCalls"], system=context["systemChars"],
                              definitions=context["toolsChars"], **totals)
        print(path.name, sample)
        samples[task["taskId"]] = sample
    if len(samples) > 1:
        if len({tuple(sorted(row["models"])) for row in samples.values()}) != 1:
            raise ValueError("Provide a single model group for comparison")
        print("runtime samples", len(samples))
        for key in ("requests", "tools", "elapsedSeconds", "inputTokens", "outputTokens",
                    "cumulative_toolResultChars", "peakCatalogChars"):
            values = {task: row[key] for task, row in samples.items()}
            if None in values.values():
                print(key, "incomplete")
                continue
            worst = max(values, key=values.get)
            print(key, dict(mean=round(sum(values.values())/len(values), 2),
                            worst=values[worst], task=worst))


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    mode = parser.add_mutually_exclusive_group(required=True)
    mode.add_argument("--generate", action="store_true")
    mode.add_argument("--native", type=Path)
    parser.add_argument("--runtime", type=Path, nargs="+", help="Monitor JSON files with sibling .md answers")
    args = parser.parse_args()
    if args.generate:
        generate(args.folder)
    for name in ("ledger.xlsx", "question.txt"):
        print(name, hashlib.sha256((args.folder / name).read_bytes()).hexdigest())
    if args.native:
        if not args.runtime:
            parser.error("--runtime is required for comparison")
        compare(args.folder, args.native, args.runtime)
