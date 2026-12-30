import assert from 'node:assert/strict';
import {readFile} from 'node:fs/promises';
import {chromium} from '../chatchat-api/web-app/node_modules/playwright-core/index.mjs';

const assets=new URL('../chatchat-api/src/main/resources/coding-monitor/',import.meta.url);
const browser=await chromium.launch({channel:'chrome',headless:true});
try{
 const page=await browser.newPage();
 const errors=[];
 page.on('pageerror',error=>errors.push(error.message));
 await page.addInitScript(()=>sessionStorage.setItem('runtime-coding-monitor-session','test'));
 const task={taskId:'main',attemptId:'run',canonicalState:'FAILED',lastEventSequence:1,question:'Test'};
 let active=true,opened;
 await page.route('http://monitor.test/**',async route=>{
  const url=new URL(route.request().url()),path=url.pathname;
  if(path.startsWith('/monitor/')){
   const file=path.split('/').at(-1)||'index.html';
   return route.fulfill({body:await readFile(new URL(file,assets)),
    contentType:file.endsWith('.js')?'text/javascript':file.endsWith('.css')?'text/css':'text/html'});
  }
  let data={};
  if(path.endsWith('/auth/me'))data={displayName:'Test',tenantId:'test'};
  if(path.endsWith('/tasks/page'))data={items:[task],total:1,page:1,totalPages:1};
  if(path.endsWith('/tasks/main'))data=task;
  if(path.endsWith('/main/events'))data=[{sequence:1,payload:JSON.stringify({codingRunId:'run',codingTaskId:'unknown'})}];
  if(path.endsWith('/coding-monitor/tasks')){
   assert.equal(url.searchParams.get('name'),'run');
   const rows=['COMPLETED','FAILED',active?'RUNNING':'COMPLETED','CANCELLED','PARTIAL','BUDGET_EXCEEDED']
    .map((status,i)=>({taskId:'linked-'+i,status,runId:'run'}));
   rows.push({taskId:'exclude',runId:'run-other',status:'FAILED'});
   const start=Number(url.searchParams.get('page'))*4;
   data={items:rows.slice(start,start+4),size:4,total:rows.length};
  }
  if(path.endsWith('/observation')){
   opened=url.searchParams.get('taskId');
   return route.fulfill({status:404,json:{code:404}});
  }
  return route.fulfill({json:{code:200,data}});
 });
 page.setDefaultTimeout(9000);
 await page.goto('http://monitor.test/monitor/');
 await page.locator('#platform-task-rows .open-task').click();
 const links=page.locator('.related-task');
 await links.filter({hasText:'执行中'}).waitFor();
 assert.equal(await links.count(),7);
 for(const label of ['已完成','异常','执行中','已取消','部分完成','预算超限','状态未知'])
  assert.equal(await links.filter({hasText:label}).count(),1);
 const tones=await links.locator('.badge').evaluateAll(nodes=>nodes.map(node=>getComputedStyle(node).backgroundColor));
 assert.equal(new Set(tones).size,5);
 if(process.env.MONITOR_SCREENSHOT)await page.locator('.related-panel').screenshot({path:process.env.MONITOR_SCREENSHOT});
 active=false;
 await links.filter({hasText:'执行中'}).waitFor({state:'detached'});
 assert.equal(await links.filter({hasText:'已完成'}).count(),2);
 await Promise.all([page.waitForResponse(r=>r.url().includes('/observation?')),links.filter({hasText:'linked-1'}).click()]);
 assert.equal(opened,'linked-1');
 assert.deepEqual(errors,[]);
 console.log('Linked task status, scope, pagination, refresh and navigation passed');
}finally{await browser.close();}
