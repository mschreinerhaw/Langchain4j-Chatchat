import { expect, test } from '@playwright/test';

const history = '**/admin/request-capture/history';

test.beforeEach(async ({ page }) => {
  await page.goto('/');
  await page.getByLabel('管理员密码').fill('fixture-admin-password');
  await page.getByRole('button', { name: '登录', exact: true }).click();
});

test('history recovers from a dropped connection and a transient proxy failure', async ({ page }) => {
  const bodies: (string | null)[] = [];
  await page.route(history, route => {
    bodies.push(route.request().postData());
    if (bodies.length === 1) return route.abort('connectionreset');
    if (bodies.length === 2) return route.fulfill({ status: 503 });
    return route.continue();
  });
  await page.getByRole('menuitem', { name: '请求日志' }).click();
  await expect(page.getByText(/已配置 \d+ 个客户端/)).toBeVisible();
  expect(bodies).toHaveLength(3);
  expect(new Set(bodies).size).toBe(1);
  await expect(page.getByText('Failed to fetch')).toHaveCount(0);
});

test('history stops retrying, then recovers without a page reload', async ({ page }) => {
  let count = 0;
  await page.route(history, route => ++count <= 3 ? route.abort() : route.continue());
  await page.getByRole('menuitem', { name: '请求日志' }).click();
  await expect(page.getByText('请求日志加载失败')).toBeVisible();
  expect(count).toBe(3);
  await page.getByRole('button', { name: '重试查询' }).click();
  await expect(page.getByText(/已配置 \d+ 个客户端/)).toBeVisible();
  expect(count).toBe(4);
});

test('history does not replay an expired session', async ({ page }) => {
  let count = 0;
  await page.route(history, route => {
    count++;
    return route.fulfill({ status: 401, json: {} });
  });
  await page.getByRole('menuitem', { name: '请求日志' }).click();
  await expect(page.getByLabel('管理员密码')).toBeVisible();
  expect(count).toBe(1);
});

test('failed refresh keeps the previous results and never retries a ZIP import', async ({ page }) => {
  await page.getByRole('menuitem', { name: '请求日志' }).click();
  await expect(page.getByText(/已配置 \d+ 个客户端/)).toBeVisible();
  await page.route(history, route => route.abort());
  await page.getByRole('button', { name: '查询历史' }).click();
  await expect(page.getByText('下方保留上次查询结果。')).toBeVisible();
  let imports = 0;
  await page.route(history + '/import', route => {
    imports++;
    return route.fulfill({ status: 503, json: { error: { message: '导入服务不可用' } } });
  });
  await page.getByLabel('上传回放包').setInputFiles({
    name: 'example.zip', mimeType: 'application/zip', buffer: Buffer.from('test')
  });
  await expect(page.getByText('导入服务不可用')).toBeVisible();
  await expect(page.getByRole('button', { name: '重试查询' })).toHaveCount(0);
  expect(imports).toBe(1);
});

test('leaving the page cancels an in-flight history request', async ({ page }) => {
  const pending = page.waitForRequest(history);
  const cancelled = page.waitForEvent('requestfailed', request => request.url().endsWith('/history'));
  await page.route(history, async route => { await cancelled; await route.abort(); });
  await page.getByRole('menuitem', { name: '请求日志' }).click();
  await pending;
  await page.getByRole('menuitem', { name: '服务概览' }).click();
  await cancelled;
});
