/** Browser regression of the real monitor assets against explicitly mocked control responses. */
import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {chromium} from '../chatchat-api/web-app/node_modules/playwright-core/index.mjs';
const assets=new URL('../chatchat-api/src/main/resources/coding-monitor/',import.meta.url);
const browser=await chromium.launch({executablePath:process.env.CHROME_PATH||'C:/Program Files (x86)/Microsoft/Edge/Application/msedge.exe',headless:true});
try{
 const page=await browser.newPage(),errors=[],calls=[];page.on('pageerror',e=>errors.push(e.message));
 const rows=[{taskId:'active',status:'RUNNING',lastError:'EXECUTION_OUTCOME_UNKNOWN',submitterName:'张三',submitterUsername:'alice',submitterUserId:'owner-id'},{taskId:'unknown',status:'RUNNING',lastError:'CANCEL_REQUESTED',submitterUserId:'legacy-id'},{taskId:'done',status:'COMPLETED',submitterUsername:'alice'},{taskId:'denied',status:'RUNNING'}].map(row=>({...row,runId:'run',name:row.taskId,createdAt:new Date().toISOString()}));
 await page.addInitScript(()=>sessionStorage.setItem('runtime-coding-monitor-session','fixture-token'));
 await page.route('http://monitor.test/**',async route=>{
  const url=new URL(route.request().url());
  if(url.pathname.startsWith('/monitor/')){const file=url.pathname==='/monitor/'?'index.html':url.pathname.split('/').at(-1);await route.fulfill({body:await readFile(new URL(file,assets)),contentType:file.endsWith('.js')?'text/javascript':file.endsWith('.css')?'text/css':'text/html'});return;}
  let data;
  if(url.pathname.endsWith('/auth/me'))data={displayName:'Fixture account'};
  else if(url.pathname.endsWith('/overview'))data={running:2,completion:{numerator:1,denominator:2},requests:3,tokens:120,
   meteredRequests:2,averageDurationMs:1200,durationSamples:2,tools:{numerator:2,denominator:3},business:{numerator:0,denominator:1},
   models:['fixture-model'],runtimeVersions:['fixture-runtime'],skillVersions:['fixture-skill@1']};
  else if(url.pathname.endsWith('/events/stream')){await route.fulfill({body:'',contentType:'text/event-stream'});return;}
  else if(url.pathname.endsWith('/events')){
   data={events:url.searchParams.has('beforeSequence')?[{sequence:1,type:'TASK_STARTED',workerId:'earlier-worker'}]:[
    {sequence:2,type:'OBSERVATION',nativeEventType:'evidence.checked',sessionId:'first-session'},
    {sequence:3,type:'FILE_CHANGED',sessionId:'first-session',occurredAt:'2026-12-06T04:00:04Z',summary:'HIDDEN_CHAIN_SENTINEL'},
    {sequence:4,type:'OBSERVATION',nativeEventType:'native.coding.recovery.prepared',workerId:'resumed-worker'}
   ]};
  }
  else if(url.pathname.endsWith('/artifacts'))data={items:[]};
  else if(url.pathname.endsWith('/tasks/run/done'))data={taskId:'done',runId:'run',name:'done',formalArtifactDeliveryStatus:'ARCHIVED',outcome:{status:'COMPLETED',lastEventSequence:72,
   validationStatus:'PASSED'},assessment:{verdict:'FAILED',scores:{evidence:72},causes:['DATA_QUALITY'],findings:[{metricId:'metric',code:'SOURCE_MISMATCH'}]},
   evidenceTrace:[{status:'UNKNOWN',toolCallId:'fixture-tool',sessionId:'first-session',observedAt:'2026-12-06T04:00:03Z'}],
   modelReceipts:[{requestId:'request',model:'fixture-model',durationMs:100,usage:{inputTokens:84,outputTokens:36,totalTokens:120},
    responseTiming:{firstModelDeltaMs:30},content:'HIDDEN_CHAIN_SENTINEL'}],settlement:{settledTokens:120}};
  else if(url.pathname.endsWith('/cancel')){
   const id=url.pathname.split('/').at(-2);calls.push(id);
   if(id==='denied'){await route.fulfill({status:403,json:{code:403,message:'Forbidden fixture'}});return;}
   const row=rows.find(x=>x.taskId===id);if(id==='active')row.status='CANCELLED';else row.stopPending=true;
   data={outcome:{status:row.status},stopState:id==='active'?'TERMINAL':'STOPPING'};
  }else {const name=url.searchParams.get('name');if(name==='stale')await new Promise(r=>setTimeout(r,300));const listed=url.searchParams.get('metric')==='finished'?rows.slice(2,3):name==='latest'?rows.slice(1,3):rows;data={items:listed,total:listed.length};}
  await route.fulfill({json:{code:200,data}});
 });
 await page.goto('http://monitor.test/monitor/');await page.locator('#view-coding-tasks').click();await page.locator('#rows tr').nth(3).waitFor();
 const column=page.locator('#list th.submitter');
 assert.equal(await column.textContent(),'提交用户');
 const submitters=page.locator('#rows tr td:nth-child(3)');
 assert.deepEqual(await submitters.allTextContents(),['张三','未记录','alice','未记录']);
 assert.equal(await submitters.first().getAttribute('title'),null);
 assert.equal(await page.locator('#rows input:disabled').count(),1);
 assert.match(await page.locator('#rows tr').nth(0).textContent(),/\u6267\u884c\u5f85\u5bf9\u8d26/);
 assert.match(await page.locator('#rows tr').nth(1).textContent(),/停止待确认/);
 await page.locator('.stop-task').first().click();
 const stopDialog=page.locator('#stop-confirm');
 assert.equal(await stopDialog.isVisible(),true);
 assert.equal(await page.evaluate(()=>document.activeElement.id),'stop-dismiss');
 assert.equal(await stopDialog.locator('li').count(),1);
 await page.keyboard.press('Escape');
 assert.equal(await stopDialog.isVisible(),false);
 assert.equal(calls.length,0);
 await page.locator('#stop-page').click();
 assert.equal(await stopDialog.locator('li').count(),3);
 await page.locator('#stop-dismiss').click();
 assert.equal(calls.length,0);
 await page.locator('#select-all').check();await page.waitForFunction(()=>document.querySelector('#selection-count').textContent.includes('3'));
 await page.locator('#stop-selected').click();
 assert.match(await page.locator('#stop-title').textContent(),/3 个任务/);
 assert.equal(await stopDialog.locator('li').count(),3);
 assert.equal(calls.length,0);
 if(process.env.STOP_SCREENSHOT)await stopDialog.screenshot({path:process.env.STOP_SCREENSHOT});
 await page.setViewportSize({width:390,height:720});
 const bounds=await stopDialog.boundingBox();
 assert.ok(bounds.x>=0&&bounds.x+bounds.width<=390&&bounds.y>=0&&bounds.y+bounds.height<=720);
 await page.locator('#stop-accept').click();
 await page.setViewportSize({width:1280,height:720});
 await page.waitForFunction(()=>document.querySelector('#stop-result').textContent.includes('已终止 1/3'));
 assert.deepEqual(calls.sort(),['active','denied','unknown']);assert.ok(!calls.includes('done'));
 assert.match(await page.locator('#stop-result').textContent(),/停止待确认 1 · 请求失败 1/);
 assert.equal(await page.locator('#rows input:checked').count(),1);
 assert.match(await page.locator('#rows tr').nth(0).textContent(),/已停止/);
 assert.match(await page.locator('#rows tr').nth(1).textContent(),/停止待确认/);
 assert.match(await page.locator('#rows tr').nth(3).textContent(),/Forbidden fixture/);
 await page.locator('#filters input[name=name]').fill('stale');await page.locator('#filters button').click();
 await page.locator('#filters input[name=name]').fill('latest');await page.locator('#filters button').click();
 await page.waitForTimeout(600);assert.equal(await page.locator('#rows tr').count(),2);
 assert.equal(await page.locator('#rows input:checked').count(),0);assert.equal(await page.locator('#stop-selected').isDisabled(),true);
 await page.getByRole('button',{name:/完成任务/}).click();
 await page.waitForFunction(()=>document.querySelectorAll('#rows tr').length===1);
 assert.match(await page.locator('#rows').textContent(),/done/);
 await page.getByTitle('done',{exact:true}).click();
 await page.locator('#timeline-panel > summary').click();
 await page.getByText('跨 Worker 恢复',{exact:true}).waitFor();
 await page.getByRole('button',{name:'加载更早事件'}).click();
 await page.getByText('任务开始',{exact:true}).waitFor();
 await page.getByRole('tab',{name:'模型指标'}).click();
 assert.equal(await page.getByText('72 / 100',{exact:true}).count(),0);
 assert.equal(await page.getByText('未评估',{exact:true}).count(),0);
 assert.match(await page.locator('#usage').textContent(),/结算 Token120/);
 await page.getByRole('tab',{name:'结果诊断'}).click();
 assert.equal(await page.getByText('SOURCE_MISMATCH',{exact:false}).count(),0);
 assert.match(await page.locator('#judgment').textContent(),/任务状态已完成.*技术交付状态ARCHIVED/);
 assert.match(await page.locator('#evidence-trace').textContent(),/已在实际请求中核对/);
 assert.equal(await page.getByText('HIDDEN_CHAIN_SENTINEL',{exact:true}).count(),0);
 assert.deepEqual(errors,[]);console.log('PASS: controls, overview filtering, accessible tabs, archived timeline and independent diagnostics (mocked API regression)');
}finally{await browser.close();}
