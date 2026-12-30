import {render,formats} from './business.mjs';
import assert from 'node:assert/strict';

// Fixed offline upstream. Only the isolated OpenCode worker executes these commands.
const code = `from openpyxl import load_workbook
from collections import Counter
from pathlib import Path
book = load_workbook("input/orders.xlsx", read_only=True, data_only=True)
orders = {k: (r, amount) for k, r, amount in list(book.worksheets[0].values)[1:]}
refunds = list(book.worksheets[1].values)[1:]
regions = Counter()
for region, amount in orders.values():
    regions[region] += amount
for key, amount in refunds:
    regions[orders[key][0]] -= amount
rows = ["# 订单净额", f"订单 {len(orders)}，退款 {len(refunds)}"]
rows.extend(f"{k} {v}" for k, v in sorted(regions.items()))
rows.append(f"净额 {sum(regions.values())}")
Path("report.md").write_text("\\n".join(rows), encoding="utf-8")
print(rows[-1])
`;
const steps=[
  ['write',{path:'net.py',content:code}],
  ['shell',{command:'python net.py'}],
  ['read',{path:'report.md'}],
];
export function workbook(format,turn,messages){
  assert.ok(formats.includes(format));
  const results=messages.filter(m=>m.role==='tool');
  assert.equal(results.length,turn-1);
  for(const [i,result] of results.entries()){
    const calls=messages.flatMap(m=>m.tool_calls??[]).filter(c=>c.id===result.tool_call_id);
    assert.equal(calls.length,1);
    assert.equal(calls[0].function.name,steps[i][0]);
    assert.deepEqual(JSON.parse(calls[0].function.arguments),steps[i][1]);
  }
  if(turn<=steps.length)return render(format,[steps[turn-1]]);
  assert.match(JSON.stringify(results.at(-1).content),/19100/);
  return 'Offline workbook complete';
}
