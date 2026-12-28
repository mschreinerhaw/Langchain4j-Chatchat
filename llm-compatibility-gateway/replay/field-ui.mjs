import {chromium} from 'playwright';
import {spawn} from 'node:child_process';
import {mkdtempSync,rmSync} from 'node:fs';
import {createServer} from 'node:http';
import {tmpdir} from 'node:os';
import {join} from 'node:path';
import {once} from 'node:events';
import assert from 'node:assert/strict';
const reserve=async()=>{
  const s=createServer().listen(0,'127.0.0.1');
  await once(s,'listening');
  const port=s.address().port;
  s.close();
  return String(port);
};
const dir=mkdtempSync(join(tmpdir(),'field-ui-'));
const admin=await reserve(),httpPort=await reserve();
const upstream=createServer((req,res)=>{
  res.writeHead(200,{'content-type':'application/json'});
  res.end(JSON.stringify({choices:[{index:0,message:{role:'assistant',content:'test'},finish_reason:'stop'}]}));
});
upstream.listen(0,'127.0.0.1');
await once(upstream,'listening');
const origin='http://127.0.0.1:'+upstream.address().port;
const server=spawn(process.execPath,['dist/server/main.js'],{env:{
  PATH:process.env.PATH,DATA_DIR:dir,ADMIN_PORT:admin,GATEWAY_HTTP_ONLY:'true',
  HTTP_TEST_PORT:httpPort,ADMIN_PASSWORD:'local-ui-test-only',GATEWAY_API_KEY:'gateway-local-key-only',
  CONFIG_ENCRYPTION_KEY:'b'.repeat(64),UPSTREAM_ALLOWED_ORIGINS:origin
},stdio:['ignore','pipe','inherit']});
const exit=once(server,'exit');
let browser;
try{
  browser=await chromium.launch({executablePath:process.env.PLAYWRIGHT_EXECUTABLE_PATH});
  const page=await browser.newPage({baseURL:'http://127.0.0.1:'+admin});
  page.setDefaultTimeout(3500);

  let probes=0;
  await page.route('**/admin/protocol-probe',r=>{
    probes++;
    return r.fulfill({json:{detected:'qwen',current:false,reasoning:'unobserved',suggested:{tools:'qwen'}}});
  });
  await page.goto('/');
  await page.getByLabel('管理员密码').fill('local-ui-test-only');
  const button=name=>page.getByRole('button',{name,exact:true});
  await button('登录').click();
  const menu=name=>page.getByRole('menuitem',{name});
  await menu('模型映射').click();
  const saved=await page.request.put('/admin/config',{data:{version:1,config:{
    services:[{id:'mock',name:'mock',origin}],
    models:[{alias:'local',upstream:'local',service:'mock'}]}}});
  assert.equal(saved.status(),200);
  await page.reload();
  await menu('模型映射').click();
  await button('手动轻量检测').click();
  await button('发送一次').waitFor();
  assert.equal(probes,0);
  await button('发送一次').click();
  await button('预填配置').click();
  await page.getByText('编辑模型映射',{exact:true}).waitFor();
  assert.equal(probes,1);
  assert.equal((await (await page.request.get('/admin/config')).json()).version,2);
  await page.reload();
  const capture='/admin/request-capture';
  const ids=[];
  for(let i=0;i<12;i++){
    if(i>=6)assert.equal((await page.request.post(capture,{data:{alias:'local'}})).status(),200);
    const response=await page.request.post('http://127.0.0.1:'+httpPort+'/v1/chat/completions',{
      headers:{authorization:'Bearer gateway-local-key-only'},
      data:{model:'local',messages:[{role:'user',content:'private-'+i}]}});
    assert.equal(response.status(),200);
    ids.push(response.headers()['x-request-id']);
  }
  await menu('请求日志').click();
  await page.getByText(/协议监控/).waitFor();
  await page.getByRole('tab',{name:'捕获请求',exact:true}).waitFor();
  const history=page.getByRole('tabpanel',{name:'捕获请求',exact:true});
  const recent=page.getByRole('tabpanel',{name:'临时请求预览',exact:true});
  const switchTab=name=>page.getByRole('tab',{name,exact:true}).click();
  const second=panel=>panel.locator('.ant-pagination-item-2').first().click();
  await history.getByText(ids[11].slice(0,8)).waitFor();
  await history.locator('tbody tr.ant-table-row input[type=checkbox]').first().check();
  await second(history);
  await history.getByText(ids[0].slice(0,8)).waitFor();
  await history.locator('tbody tr.ant-table-row input[type=checkbox]').first().check();
  await button('导出勾选 (2)').waitFor();
  await switchTab('临时请求预览');
  await recent.getByText(ids[11].slice(0,8),{exact:true}).waitFor();
  await second(recent);
  await recent.getByText(ids[6],{exact:true}).waitFor();
  await switchTab('捕获请求');
  await history.getByText(ids[0].slice(0,8)).waitFor();
  await history.getByPlaceholder('网关或 Runtime 请求 ID').fill(ids[10]);
  await button('查询历史').click();
  await history.getByText(ids[10].slice(0,8)).waitFor();
  assert.equal(await history.locator('tbody tr.ant-table-row').count(),1);
  await switchTab('临时请求预览');
  await recent.getByText(ids[6],{exact:true}).waitFor();
  const download=page.waitForEvent('download');
  await button('导出脱敏协议结构').click();
  await (await download).delete();
  await button('清除全部预览').click();
  await recent.getByText(/暂无临时预览/).waitFor();
  assert.ok(await button('导出脱敏协议结构').isDisabled());
  await menu('配置与审计').click();
  await page.getByRole('button',{name:'回滚',exact:true,disabled:false}).first().click();
  await page.getByRole('dialog',{name:'将配置 v1 作为新版本发布'}).waitFor();
  assert.equal((await (await page.request.get('/admin/config')).json()).version,2);
  console.log(JSON.stringify({history:12,preview:6,independentPages:true,mockProbe:probes,unpublished:true,monitor:true,exportDisabled:true,rollbackDialog:true}));
}finally{
  upstream.close();
  await browser?.close();
  if(server.exitCode===null)server.kill();
  await exit;
  rmSync(dir,{recursive:true,force:true});
}
