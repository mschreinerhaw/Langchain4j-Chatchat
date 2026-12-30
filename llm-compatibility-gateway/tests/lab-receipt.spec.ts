import { expect,test } from '@playwright/test';

test('lab distinguishes missing connection and lost response without a second POST',async ({page})=>{
  const config={services:[{id:'test',name:'fixture',origin:'http://localhost',framework:'openai'}],
    models:[{alias:'test',upstream:'test',service:'test',rules:[],capabilities:{},enabled:true}]};
  const attempts:string[]=[];
  const checks:string[]=[];
  await page.route('**/admin/**',async route=>{
    const request=route.request();
    const path=new URL(request.url()).pathname;
    if(path==='/admin/lab'){
      attempts.push(request.headers()['x-lab-attempt']);
      if(attempts.length===1)return route.abort();
      if(attempts.length===2)return route.fulfill({body:'{"stage":"accepted","value":{"requestId":"received"}}\n'});
      return route.fulfill({body:'{"stage":"result","value":{"status":200},"ms":5}'});
    }
    if(path.startsWith('/admin/lab/status/')){
      checks.push(path.split('/').pop()!);
      return route.fulfill({json:checks.length===1?{stage:'unknown'}:
        {requestId:'received',stage:'upstream_response',gatewayRequestId:'demo-221'}});
    }
    return route.fulfill({json:path==='/admin/config'?{version:1,config,apiBaseUrl:'https://localhost:8443'}:
      {checks:[],metrics:[],overview:{}}});
  });
  await page.goto('/');
  await page.getByRole('menuitem',{name:'请求实验室'}).click();
  const send=page.getByRole('button',{name:'发送请求'});
  await send.click();
  await expect(page.getByText(/未查到受理记录/)).toBeVisible();
  await send.click();
  await expect(page.getByText(/已收到上游响应.*demo-221/)).toBeVisible();
  expect(attempts).toEqual(checks);
  await send.click();
  await expect(page.getByText(/HTTP 200/)).toBeVisible();
  expect(attempts).toHaveLength(3);
  expect(checks).toHaveLength(2);
});
