import { expect, test } from '@playwright/test';

test('published parser, reasoning and mixed content survive refresh', async ({page}) => {
  await page.goto('/');
  await page.getByLabel('管理员密码').fill('fixture-admin-password');
  await page.getByRole('button', {name:'登录', exact:true}).click();
  const models = page.getByRole('menuitem', {name:'模型映射'});
  await models.click();
  await page.getByRole('button', {name:'新增映射'}).click();
  const alias = 'parser-ui-' + Date.now();
  await page.getByLabel('上游模型 ID', {exact:true}).fill('mock-model');
  await page.getByRole('combobox', {name:'支持模型',exact:true}).fill(alias);
  const input = page.locator('#protocolText');
  const config = {tools:'qwen25',reasoning:'think-tags'};
  await input.fill(JSON.stringify(config));
  await page.locator('.ant-form-item').filter({hasText:'修改配置后点击验证并发布'}).locator('.ant-select').last().click();
  await page.getByText('开启正文混排',{exact:true}).last().click();
  await page.getByRole('button',{name:'验证并发布'}).click();
  await expect(page.getByText(/解析器与正文混排已回读核对/)).toBeVisible();
  await page.reload();
  await models.click();
  const row = page.getByRole('row').filter({hasText:alias});
  await expect(row).toContainText('正文混排 · 开启');
  await row.getByRole('button',{name:'编辑',exact:true}).click();
  expect(JSON.parse(await input.inputValue())).toEqual({...config,allowToolText:true});
});
