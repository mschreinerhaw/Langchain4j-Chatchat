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
const evidence=process.env.HISTORY_SCREENSHOTS;
if(evidence)mkdirSync(evidence,{recursive:true});
async function shot(p,name,target){
  if(!evidence)return;
  await p.evaluate(()=>document.fonts.ready);
  await p.waitForTimeout(400);
  await p.mouse.move(5,5);
  if(target)await target.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
  else await p.screenshot({path:evidence+'/'+name+'.png',animations:'disabled'});
}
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
    if(name==='task'){
      assert.ok(records.some(r=>r.outcome==='normal')&&records.some(r=>r.outcome==='error'));
      assert.equal(new Set(records.map(r=>r.task)).size,1);
      assert.ok(records.every(r=>!!r.principal&&!!r.session&&!!r.task&&!!r.attempt&&!!r.requestId));
      await shot(b,'import',b.locator('.ant-card').filter({has:b.getByText('导入回放 · '+count+' 条',{exact:true})}).last());
    }
    if(name==='session'){
      assert.doesNotMatch(bytes.toString(),/demo-task-private|demo-attempt-private|isolated-tenant|isolated-user|demo-runtime/);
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
  const historyCard=a.locator('.ant-card').filter({has:button(a,'捕获设置')}).last();
  await shot(a,'history',historyCard);
  await button(a,'捕获设置').click();
  const settings=a.getByRole('dialog');
  await settings.getByText('按任务捕获',{exact:true}).click();
  await shot(a,'settings',settings);
  await a.keyboard.press('Escape');
  // A migrated instance can also have unbound legacy rows with these demo IDs.
  const scope=a.getByRole('combobox',{name:'筛选客户端'});
  await scope.focus();await scope.press('ArrowDown');await scope.press('Enter');
  const taskRows=await filter('任务 ID 或匿名标识','stand-task');
  assert.equal(taskRows.length,7);
  await transfer('task',button(rows.first(),'导出任务'),7);
  await filter('任务 ID 或匿名标识','');
  const sessions=await filter('会话 ID 或匿名标识','demo-session-private');
  assert.equal(sessions.length,2);
  await rows.first().getByText('demo-qwen').waitFor();
  await button(rows.first(),'会话详情').click();
  const timeline=a.getByRole('dialog');
  await button(timeline,'导出完整会话 ZIP').waitFor();
  assert.equal(await timeline.locator('tbody tr.ant-table-row').count(),2);
  await button(timeline,'保留当前会话').click();
  await button(timeline,'取消保留').waitFor();
  const pinned=await (await a.request.post(path,{data:{session:'demo-session-private',principal:sessions[0].principal}})).json();
  assert.ok(pinned.rows.every(r=>r.pin>Date.now()));
  await shot(a,'session',timeline);
  await button(timeline,'取消保留').click();
  await button(timeline,'保留当前会话').waitFor();
  data.pin=true;
  await timeline.locator('.ant-modal-close').click();
  await timeline.waitFor({state:'hidden'});
  await button(rows.first(),'详情').click();
  await a.getByRole('tab',{name:'上游响应'}).click();
  await shot(a,'frames',a.getByRole('dialog'));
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
  await shot(a,'diagnosis',modal);
  await transfer('repair',button(modal,'导出 ZIP').first(),1);
  await button(modal,'预填建议配置').click();
  await a.getByText('编辑模型映射',{exact:true}).waitFor();
  const parser=b.getByRole('combobox',{name:'离线解析器'});
  await parser.focus();
  await parser.press('ArrowDown');
  await parser.press('Enter');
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
  assert.ok(audit.audit.filter(x=>x.action==='import'&&x.ok).length>=7);
  for(const mode of ['仅元数据','按任务捕获','连续捕获']){
    await button(b,'捕获设置').click();
    const dialog=b.getByRole('dialog');
    await dialog.getByText(mode,{exact:true}).click();
    if(mode==='按任务捕获'){
      const client=dialog.getByRole('combobox',{name:/绑定客户端/});
      await client.focus();await client.press('ArrowDown');await client.press('Enter');
      await dialog.getByPlaceholder('输入原始标识，保存后仅保留匿名值').fill('demo-task-private');
    }
    const saved=b.waitForResponse(r=>r.url().endsWith(path+'/policy'));
    await button(dialog,'保存捕获设置').click();
    const response=await saved;
    assert.equal(response.status(),200);
    await b.locator('.capture-bar').getByText(mode,{exact:true}).waitFor();
  }
  data.policySaved=true;
  writeFileSync('local/ui.json',JSON.stringify(data,null,2));
}finally{await browser.close();}
