from openpyxl import Workbook
from pathlib import Path
from collections import Counter
from json import dumps

book = Workbook()
orders = book.active
orders.title = "订单"
orders.append(["订单号", "地区", "订单金额"])
refunds = book.create_sheet("退款")
refunds.append(["订单号", "退款金额"])
totals = Counter()
for i in range(1, 61):
    region = ["华北", "华东", "华南"][i % 3]
    amount = 100 + (37 * i) % 460
    key = f"O{i:03d}"
    orders.append([key, region, amount])
    totals[region] += amount
    for n in range(int(i % 4 == 0) + int(i % 12 == 0)):
        refund = 13 + n + i % 7
        refunds.append([key, refund])
        totals[region] -= refund
Path("input").mkdir(exist_ok=True)
book.save("input/orders.xlsx")
print(dumps(dict(totals), ensure_ascii=False), sum(totals.values()))
