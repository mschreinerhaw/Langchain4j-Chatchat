import { test, expect } from '@playwright/test';

test('protocol controls explain the selected service and reject incompatible combinations', async ({page})=>{
  const services = [
    {id:'lite', name:'Qwen · LiteLLM', framework:'litellm'},
    {id:'native', name:'Qwen · 直连', framework:'openai',protocol:{tools:'qwen25'}}
  ];
  const models = [{alias:'qwen3.8-27b', upstream:'Qwen3.8-27B',service:'lite',enabled:true,
    processingMode:'FRAMEWORK', capabilities:{}, rules:[],sseEnd:'require_done'}];
  await page.route('**/admin/**',route=>route.fulfill({json:route.request().url().endsWith('/config')?
    {version:1,config:{services,models}}:{checks:[],metrics:[],overview:{}}}));
  await page.goto('/');
  await page.getByRole('menuitem',{name:'模型映射'}).click();
  await page.getByRole('button',{name:'编辑',exact:true}).click();
  const dialog=page.getByRole('dialog');
  await expect(dialog.getByText('此服务由 LiteLLM 处理工具调用')).toBeVisible();
  await expect(dialog.getByLabel('协议策略')).toBeHidden();
  const select = async (field:string,option:string)=>{
    await dialog.getByLabel(field,{exact:true}).click({force:true});
    await page.locator('.ant-select-dropdown:visible').getByText(option,{exact:true}).click();
  };
  await select('关联服务','Qwen · 直连');
  await expect(dialog.getByRole('status')).toContainText('Qwen2.5');
  await select('协议策略','仅对比，不改变当前结果');
  await expect(dialog.getByRole('status')).toContainText('自动识别仅用于对比');
  await select('协议策略','自动识别工具格式');
  await expect(dialog.getByRole('status')).toContainText('自适应');
  await expect(dialog.getByLabel('工具解析器')).toBeHidden();
  await select('协议策略','手动设置或沿用服务配置');
  await expect(dialog.getByRole('status')).toContainText('继承关联服务');
  await select('协议策略','固定格式，拒绝夹带说明文字');
  await expect(dialog.getByRole('status')).toContainText('Qwen2.5');
  await select('关联服务','Qwen · LiteLLM');
  const publish=dialog.getByRole('button',{name:'验证并发布'});
  await expect(publish).toBeDisabled();
  await dialog.getByText('清除本模型的协议覆盖').click();
  await expect(publish).toBeEnabled();
});
