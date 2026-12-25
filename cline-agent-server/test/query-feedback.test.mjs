import test from 'node:test';
import assert from 'node:assert/strict';
import {queryWindow,resultRange} from '../src/analysis-progress.mjs';

test('pagination only suggests an unpaged, compatible result',()=>{
  const input={sql:'select k from t where k>5 order by k',tables:{t:'ref:a'}};
  const full={window:queryWindow(input,[]),resultTable:'r_original',resultRef:{path:'output/result/test.json'},rows:87};
  const query=tail=>({...input,sql:input.sql+tail});
  const page=queryWindow(query(' OFFSET 3'),[full]);
  assert.equal(page.hint.resultTable,full.resultTable);
  assert.equal(queryWindow(query(' LIMIT 3 OFFSET 6'),[{window:page}]).hint.resultTable,undefined);
  assert.equal(queryWindow(query(' LIMIT 10'),[{...full,sampleScope:{}}]).hint,undefined);
  assert.equal(queryWindow({...query(' offset 1'),tables:{t:'ref:b'}},[full]).hint,undefined);
  assert.equal(queryWindow({sql:input.sql.replace('>5','>8')+' OFFSET 3',tables:input.tables},[full]).hint,undefined);
});

test('row ranges preserve JSON strings, nesting and exact integers',()=>{
  const data='[{"x":1}, {"k":9007199254740993,"v":[",]","a\\"b"]}, {"k":3}]';
  const page=resultRange(data,1,1);
  assert.equal(page.total,3);
  assert.equal(page.text,'[{"k":9007199254740993,"v":[",]","a\\"b"]}]');
  assert.equal(page.nextStartRow,2);
  assert.equal(resultRange(data,3,1).text,'[]');
  assert.ok(resultRange(data,4,1).error);
  assert.ok(resultRange(data,-1,1).error);
  assert.equal(resultRange('[]',0,1).total,0);
  const large=JSON.stringify(Array(50).fill(['\u5b57'.repeat(100)]));
  const first=resultRange(large,0,50);
  assert.ok(Buffer.byteLength(first.text)<=6144 && first.nextStartRow>3);
  assert.equal(JSON.parse(first.text).length,first.nextStartRow);
});
