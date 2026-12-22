/** Browser regression of the real monitor assets against explicitly mocked control responses. */
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {chromium} from '../chatchat-api/web-app/node_modules/playwright-core/index.mjs';
const assets=new URL('../chatchat-api/src/main/resources/coding-monitor/',import.meta.url);
const browser=await chromium.launch({executablePath:process.env.CHROME_PATH||'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',headless:true});
try{
 const page=await browser.newPage(),errors=[],calls=[];page.on('pageerror',e=>errors.push(e.message));
 await page.addInitScript(()=>sessionStorage.setItem('runtime-coding-monitor-session','fixture-token'));
 const rows=['sql-generation-a','python-studio-b','python-context-c','python-reuse-d','ordinary','text-turn'].map((runId,i)=>({
  runId,taskId:'native-'+i,name:i===5?'OpenCode 文本回合':'Python',deliveryMode:i===5?'TEXT':undefined,lastError:'OPENCODE_TIMEOUT',failureSummary:'OpenCode 连接超时',status:'RUNNING',engineType:'OPENCODE',createdAt:new Date().toISOString()
 }));
 await page.route('http://monitor.test/**',async route=>{
  const url=new URL(route.request().url());
  if(url.pathname.startsWith('/monitor/')){
   const file=url.pathname==='/monitor/'?'index.html':url.pathname.split('/').at(-1);
   return route.fulfill({body:await readFile(new URL(file,assets)),contentType:file.endsWith('.js')?'application/javascript':file.endsWith('.css')?'text/css':'text/html; charset=utf-8'});
  }
  let data={items:[],total:0};
  if(url.pathname.endsWith('/auth/me'))data={displayName:'Fixture account'};
  if(url.pathname.endsWith('/cancel')){
   calls.push(url.pathname);
   rows[1].status='CANCELLED';
   data={outcome:{status:'CANCELLED'},stopState:'TERMINAL'};
  }
  if(url.pathname.endsWith('/tasks')){
   const studio=url.searchParams.get('studio');
   calls.push(studio);
   // New server handles SQL. Old server ignores the Python filter.
   data=!studio?{studio:'',items:[rows[4]],total:1}:studio==='text'?{studio,items:[rows[5]],total:1}:studio==='sql'?{studio,items:rows.slice(0,1),total:1}:{items:rows,total:rows.length};
  }
  await route.fulfill({json:{code:200,data}});
 });
 page.setDefaultTimeout(5000);
 await page.goto('http://monitor.test/monitor/');
 for(const [source,count] of [['sql',1],['python',3],['text',1],['coding',1]]){
  await page.click('#view-'+source+'-tasks');
  await page.waitForFunction(n=>document.querySelectorAll('#rows tr').length===n,count);
  await page.waitForFunction(source=>document.querySelector('#rows')?.textContent.includes('native-'+({sql:0,python:1,coding:4,text:5})[source]),source);
  assert.doesNotMatch(await page.locator('#rows').innerText(),/opencode/i);
  assert.match(await page.locator('#rows').innerText(),/Agent 连接超时/);
  assert.equal(await page.locator('#rows .action-preview').first().getAttribute('title'),'Agent_TIMEOUT');
  assert.equal(await page.locator('#task-metrics').isVisible(),source==='coding');
  assert.equal(await page.locator('#rows input:checked').count(),0);
  assert.equal(await page.locator('#view-'+source+'-tasks').getAttribute('aria-pressed'),'true');
  await page.locator('#rows input').first().check();
  if(source==='python'){
   page.once('dialog',dialog=>dialog.accept());
   await page.click('#stop-selected');
   await page.waitForFunction(()=>document.querySelector('#stop-result').textContent.includes('已终止 1/1'));
   assert.equal(calls.filter(path=>path?.endsWith('/cancel')).length,1);
   assert.ok(calls.some(path=>path?.endsWith('/python-studio-b/native-1/cancel')));
  }
 }
 assert.ok(calls.includes('sql')&&calls.includes('python'));
 assert.deepEqual(errors,[]);
 console.log('PASS Studio source filters, legacy compatibility, selection isolation (fixture API)');
}finally{await browser.close();}
