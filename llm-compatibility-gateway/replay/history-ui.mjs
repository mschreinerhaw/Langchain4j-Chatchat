// Two disposable, distinct admin instances. No inference or tool endpoints are called.
import {chromium} from 'playwright';
import assert from 'node:assert/strict';
import {mkdirSync,readFileSync,writeFileSync} from 'node:fs';
import {unpack} from '../dist/server/replay-zip.js';
const browser=await chromium.launch({executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH});
mkdirSync('local',{recursive:true});
const path='/admin/request-capture/history';
const button=(page,name)=>page.getByRole('button',{name,exact:true});
const data={};
async function login(slot){
  const baseURL=process.env['DEMO_URL_'+slot];
  assert.ok(/^http:\/\/127\.0\.0\.1:\d+$/.test(baseURL));
  const p=await browser.newPage({baseURL,viewport:{width:1700,height:1050}});
  p.setDefaultTimeout(12000);
  p.on('pageerror',e=>console.error(e.message));
  await p.addInitScript(()=>{
    const send=window.fetch;
    window.fetch=async(...args)=>{
      const res=await send(...args);
      if(String(args[0]).includes('/history/import'))window.imported=await res.clone().json();
      return res;
    };
  });
  await p.goto('/');
  await p.getByLabel('管理员密码').fill(process.env['DEMO_PASS_'+slot]);
  await button(p,'登录').click();
  const loaded=p.waitForResponse(r=>r.url().endsWith(path));
  await p.getByRole('menuitem',{name:'请求日志'}).click();
  const {rows}=await (await loaded).json();
  console.log('instance',slot,'rows',rows.length);
  return p;
}
try{
  const a=await login(35),b=await login(36);
  const table=a.locator('.ant-table-wrapper').filter({hasText:'请求 ID'}).filter({hasText:'导出会话'}).first();
  const rows=table.locator('tbody tr.ant-table-row');
  const filter=async(name,value)=>{
    await a.getByPlaceholder(name).fill(value);
    const res=a.waitForResponse(r=>r.url().endsWith(path));
    await button(a,'查询历史').click();
    return (await (await res).json()).rows;
  };
  async function transfer(name,control,count){
    const download=a.waitForEvent('download');
    await control.click();
    const file='local/'+name+'.zip';
    await (await download).saveAs(file);
    const bytes=readFileSync(file);
    const {records}=unpack(bytes);
    assert.equal(records.length,count);
    assert.doesNotMatch(bytes.toString(),/demo-session-private|private-question|seed-private|gateway_echo|sensitive-business|forbidden-secret|private-tool-result|Bearer |demo-qwen|demo-invalid/);
    await b.evaluate(()=>window.imported=null);
    const incoming=b.waitForResponse(r=>r.url().includes(path+'/import'));
    await b.getByLabel('上传回放包').setInputFiles(file);
    const response=await incoming;
    await b.waitForFunction(()=>!!window.imported);
    const json=await b.evaluate(()=>window.imported);
    await b.getByText('导入回放 · '+count+' 条',{exact:true}).waitFor();
    assert.ok(response.ok(),JSON.stringify(json));
    assert.equal(json.rows.length,count);
    const results=json.rows.flatMap(r=>r.results);
    data[name]={count,results:results.map(r=>[r.detected,r.actual,r.current,r.tested])};
    console.log(name,JSON.stringify(data[name]));
    if(name==='session'){
      assert.ok(records[0].upstream.events.at(-1)==='done');
      const id=records[0].gateway.links[0];
      assert.ok(id);
      assert.equal(records[1].inbound.messages.at(-1).resultOf,id);
      assert.equal(records[1].inbound.messages[1].calls[0].id,id);
      assert.ok(results.every(r=>r.matches&&r.current==='calls/t1'));
    }
    if(name==='error')assert.equal(results[0].current,'rejected');
    if(name==='repair'){
      assert.equal(results[0].current,'text');
      assert.equal(results[0].tested,'calls/t1');
      assert.equal(results[0].suggested.tools,'qwen');
    }
  }
  const sessions=await filter('会话 ID 或匿名标识','demo-session-private');
  assert.equal(sessions.length,2);
  await rows.first().getByText('demo-qwen').waitFor();
  await button(rows.first(),'详情').click();
  await a.getByRole('tab',{name:'网关结果'}).click();
  await a.keyboard.press('Escape');
  await transfer('normal',button(rows.first(),'导出 ZIP'),1);
  await transfer('session',button(rows.first(),'导出会话'),2);
  await rows.nth(0).locator('input[type=checkbox]').check();
  await rows.nth(1).locator('input[type=checkbox]').check();
  await transfer('selection',button(a,'导出勾选 (2)'),2);
  await transfer('filter',button(a,'按条件导出 ZIP'),2);
  assert.equal((await filter('网关或 Runtime 请求 ID','seed-private-1')).length,1);
  await filter('网关或 Runtime 请求 ID','');
  await filter('会话 ID 或匿名标识','');
  const error=rows.filter({hasText:'demo-invalid'}).first();
  await transfer('error',button(error,'导出 ZIP'),1);
  await a.getByRole('menuitem',{name:'模型映射'}).click();
  const row=a.getByRole('row').filter({hasText:'demo-unconfigured'}).first();
  await button(row,'历史协议诊断').click();
  const modal=a.getByRole('dialog');
  await button(modal,'预填建议配置').waitFor();
  await transfer('repair',button(modal,'导出 ZIP'),1);
  await button(modal,'预填建议配置').click();
  await a.getByText('编辑模型映射',{exact:true}).waitFor();
  await b.getByRole('combobox',{name:'离线解析器'}).click();
  await b.locator('.ant-select-item-option-content').getByText('openai',{exact:true}).first().click({timeout:2000}).catch(async()=>{
    await b.locator('.ant-select-item-option-content').filter({hasText:/^openai$/}).first().click();
  });
  await b.evaluate(()=>window.imported=null);
  await button(b,'重新验证上传包').click();
  await b.waitForFunction(()=>!!window.imported);
  const switched=await b.evaluate(()=>window.imported.rows[0].results[0]);
  assert.equal(switched.trial,'openai');
  assert.equal(switched.tested,'text');
  data.switched=true;
  const tampered=readFileSync('local/normal.zip');
  tampered[44]^=1;
  assert.equal((await b.request.post(path+'/import',{data:tampered,headers:{'content-type':'application/zip'}})).status(),422);
  const outsider=await browser.newContext({baseURL:process.env.DEMO_URL_36});
  assert.equal((await outsider.request.post(path+'/export',{data:{scope:'filter',filter:{}}})).status(),401);
  assert.equal((await outsider.request.post(path+'/import',{data:tampered,headers:{'content-type':'application/zip'}})).status(),401);
  await outsider.close();
  data.tamperRejected=true;
  data.loginRequired=true;
  const audit=await (await b.request.post(path,{data:{}})).json();
  assert.equal(audit.rows.length,0);
  assert.equal(audit.audit[0].ok,0);
  assert.ok(audit.audit.filter(x=>x.action==='import'&&x.ok).length>=6);
  writeFileSync('local/ui.json',JSON.stringify(data,null,2));
}finally{await browser.close();}
