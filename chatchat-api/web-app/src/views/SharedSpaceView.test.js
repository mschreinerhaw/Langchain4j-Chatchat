/* @vitest-environment jsdom */
import { createApp, nextTick } from 'vue';
import { afterEach, expect, test, vi } from 'vitest';
import SharedSpaceView from './SharedSpaceView.vue';
import { apiRequest } from '../services/api';

vi.mock('../services/api', () => ({ apiRequest: vi.fn() }));

let app;
let host;
afterEach(() => {
  app?.unmount();
  host?.remove();
  apiRequest.mockReset();
});
const flush = async () => {
  await new Promise(resolve => setTimeout(resolve, 0));
  await nextTick();
};
const space = { id: 'team', name: '财务共享空间', usedBytes: 0, quotaBytes: 2048 * 1024 ** 2, access: 'READER' };
const mount = async admin => {
  host = document.createElement('div');
  document.body.append(host);
  app = createApp(SharedSpaceView, { admin });
  app.mount(host);
  await flush();
};
const button = name => Array.from(host.querySelectorAll('button')).find(item => item.textContent.trim() === name);

test('administrator enters the Silo login before viewing and assigning shared members', async () => {
  apiRequest.mockImplementation(async (path, options) => {
    if (path === '/shared-spaces/session') return options.method === 'POST';
    if (path === '/shared-spaces?admin=true') return [space];
    if (path === '/shared-spaces/users') return [{ id: 'user-a', name: '成员甲' }];
    if (path === '/shared-spaces/team/members') return [];
    if (path === '/shared-spaces/team/members/user-a') return null;
    if (path.startsWith('/shared-spaces/team/files?')) return [];
    throw new Error(path);
  });
  await mount(true);
  expect(host.textContent).toContain('Silo 管理员登录');
  expect(apiRequest.mock.calls.map(call => call[0])).toEqual(['/shared-spaces/session']);
  const [key, password] = host.querySelectorAll('input');
  key.value = 'fixture-admin';
  key.dispatchEvent(new Event('input'));
  password.value = 'fixture-secret';
  password.dispatchEvent(new Event('input'));
  host.querySelector('form').dispatchEvent(new Event('submit', { cancelable: true }));
  await flush();
  expect(apiRequest).toHaveBeenCalledWith('/shared-spaces/session', expect.objectContaining({
    method: 'POST', body: JSON.stringify({ accessKey: 'fixture-admin', secretKey: 'fixture-secret' }),
  }));
  host.querySelector('.shared-space-row').click();
  await flush();
  button('成员').click();
  await flush();
  const user = host.querySelector('select');
  user.value = 'user-a';
  user.dispatchEvent(new Event('change'));
  host.querySelector('form').dispatchEvent(new Event('submit', { cancelable: true }));
  await flush();
  expect(apiRequest).toHaveBeenCalledWith('/shared-spaces/team/members/user-a', expect.objectContaining({
    method: 'PUT', body: JSON.stringify({ access: 'READER' }),
  }));
});

test('a read-only member sees assigned files without Silo credentials or write actions', async () => {
  apiRequest.mockImplementation(async path => path === '/shared-spaces?admin=false' ? [space]
    : [{ id: 'versioned-file', name: '汇总.csv', size: 10, createdAt: 1700000000000 }]);
  await mount(false);
  host.querySelector('.shared-space-row').click();
  await flush();
  expect(host.textContent).toContain('汇总.csv');
  expect(button('下载')).toBeDefined();
  expect(button('上传文件')).toBeUndefined();
  expect(button('移入回收站')).toBeUndefined();
  expect(apiRequest.mock.calls.every(call => !call[0].includes('/session'))).toBe(true);
});
