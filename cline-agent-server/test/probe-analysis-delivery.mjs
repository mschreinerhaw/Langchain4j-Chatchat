// Run in the offline Worker image with a disposable /workspace.
import assert from 'node:assert/strict';
import {mkdir,readFile,writeFile,symlink,unlink} from 'node:fs/promises';
import {execFileSync} from 'node:child_process';
import {fileURLToPath} from 'node:url';
import {createHash} from 'node:crypto';
import {deliveryCheck} from '../src/delivery-browser.mjs';
const script=name=>fileURLToPath(new URL('../src/'+name,import.meta.url));
const sha=data=>createHash('sha256').update(data).digest('hex');
process.chdir('/workspace');
await mkdir('work');
await mkdir('output/chart',{recursive:true});
await writeFile('work/test.py',`
from matplotlib import font_manager, pyplot
from runtime_export import xlsx, png
import pandas as pd
import io
from openpyxl import load_workbook
df=pd.DataFrame({'label':['=1+2','b'],'value':[1.5,2]})
sheet=load_workbook(io.BytesIO(xlsx(df))).active
assert sheet['A2'].data_type=='s' and sheet['A2'].value=='=1+2' and sheet['B2'].value==1.5
assert png(df,'label','value').startswith(bytes.fromhex('89504e47'))
assert not pyplot.get_fignums()
from openpyxl.styles import Color, Font
from openpyxl import Workbook, load_workbook
assert font_manager.findfont('WenQuanYi Micro Hei',fallback_to_default=False)
pyplot.plot([1,2,3])
pyplot.savefig('output/chart/chart.png')
assert Color(rgb='#abcdef').rgb == Color(rgb='abcdef').rgb
assert Color(rgb='ff223344').rgb == 'ff223344'
try:
    Color(rgb='invalid')
    raise AssertionError()
except ValueError:
    pass
book=Workbook()
book.active['A1'].value=42
book.active['A1'].font=Font(bold=True,color='#123456')
book.active['B1'].font=book.active['A1'].font
book.active['B1'].alignment=book.active['A1'].alignment
book.active['A1'].font=Font(bold=False)
book.save('work/check.xlsx')
copied=load_workbook('work/check.xlsx').active['B1'].font
assert copied.bold and copied.color.rgb=='00123456'

assert load_workbook('work/check.xlsx').active['A1'].value==42
`);
execFileSync('python3',['-I','-B',script('opencode-python-entry.py'),'/workspace/work/test.py']);
const md='# Summary\n\n<script>alert(1)</script>\n\n|a|b|\n|--|--|\n|1|2|\n\n![trend](chart/chart.png)';
await writeFile('output/report.md',md);
const execute=({input})=>JSON.parse(execFileSync(process.execPath,[script('browser-preview.mjs')],{input,timeout:35000,maxBuffer:6*1024*1024}));
assert.equal(await deliveryCheck(execute),null);
await writeFile('output/another.md','other');
assert.equal(await deliveryCheck(execute,true),null);
await unlink('output/another.md');
await symlink('/etc/passwd','output/escape.png');
assert.equal((await deliveryCheck(execute,true)).status,'UNAVAILABLE');
await unlink('output/escape.png');
const result=await deliveryCheck(execute,true);
assert.equal(result.status,'PASSED',JSON.stringify(result));
assert.ok(Number.isInteger(result.elapsedMs)&&result.elapsedMs>0);
const page=await readFile(result.entry,'utf8');
assert.equal(sha(page),result.entrySha256);
assert.equal(result.markdownSha256,sha(md));
assert.equal(await readFile('output/report.md','utf8'),md);
assert(!page.includes('<script>'));
assert(page.includes('<table>')&&page.includes('data:image/png;base64,'));
assert.equal((await deliveryCheck(execute,true)).entrySha256,result.entrySha256);
await unlink(result.entry);
await unlink('output/report.md');
await mkdir('output/result');
await writeFile('output/result/report.md',md.replace('chart/chart.png','other/chart.png'));
assert.equal(await deliveryCheck(execute,true),null);
await writeFile('output/result/report.md',md);
assert.equal((await deliveryCheck(execute,true)).entrySha256,result.entrySha256);
console.log('Python, chart, workbook, offline rendering, isolation and repeat verification passed');
