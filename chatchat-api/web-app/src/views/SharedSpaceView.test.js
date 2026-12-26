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
    if (path === '/shared-spaces/access') return { authorized: false };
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
  expect(apiRequest.mock.calls.map(call => call[0])).toEqual(['/shared-spaces/access']);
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
  expect(host.textContent).toContain('成员管理');
  const user = host.querySelector('select');
  user.value = 'user-a';
  user.dispatchEvent(new Event('change'));
  host.querySelector('form').dispatchEvent(new Event('submit', { cancelable: true }));
  await flush();
  expect(apiRequest).toHaveBeenCalledWith('/shared-spaces/team/members/user-a', expect.objectContaining({
    method: 'PUT', body: JSON.stringify({ access: 'READER' }),
  }));
});

test('bucket requests one page at a time and resets the cursor on size changes', async () => {
  const requests=[];
  apiRequest.mockImplementation(async path => {
    if(path==='/shared-spaces/access')return {authorized:true};
    if(!path.startsWith('/shared-spaces/silo/objects'))return [];
    const params=new URL(path,'https://local').searchParams;
    const after=params.get('after');
    requests.push([after,params.get('pageSize')]);
    return {bucket:'bucket',prefix:'',items:[{name:after?'末项':'目录',folder:true}],next:after?null:'目录/'};
  });
  await mount(true);
  button('文件管理').click();
  await flush();
  expect(requests).toEqual([['','20']]);
  button('下一页').click();
  await flush();
  expect(requests.at(-1)).toEqual(['目录/','20']);
  expect(button('下一页').disabled).toBe(true);
  expect(host.textContent).toContain('第 2 页');
  button('上一页').click();
  await flush();
  expect(requests.at(-1)).toEqual(['','20']);
  button('下一页').click();
  await flush();
  const select=host.querySelector('select[aria-label="每页条数"]');
  select.value='50';
  select.dispatchEvent(new Event('change'));
  await flush();
  expect(requests.at(-1)).toEqual(['','50']);
  expect(button('上一页').disabled).toBe(true);
});

test('file management is reachable before any shared spaces exist', async () => {
  apiRequest.mockImplementation(async path => path === '/shared-spaces/access' ? { authorized: true }
    : path.startsWith('/shared-spaces/silo/objects') ? {bucket:'test-bucket',prefix:'',items:[]} : []);
  await mount(true);
  button('文件管理').click();
  await flush();
  expect(button('文件管理').getAttribute('aria-pressed')).toBe('true');
  expect(host.textContent).toContain('test-bucket');
  expect(button('上传文件')).toBeDefined();
  expect(button('共享空间文件')).toBeUndefined();
  expect(host.querySelector('.shared-space-list')).toBeNull();
  expect(button('新建空间')).toBeUndefined();
  button('共享空间').click();
  await flush();
  expect(host.querySelector('.bucket')).toBeNull();
  button('新建空间').click();
  await nextTick();
  expect(host.querySelector('.shared-space-detail form').textContent).toContain('空间名称');
});

test('administrators manage members, files and trash within the same shared space', async () => {
  const file = { id: 'upload', name: '汇总.csv', size: 10, createdAt: 1700000000000 };
  let uploaded = false;
  let trashed = false;
  const filesPath = '/shared-spaces/team/files';
  apiRequest.mockImplementation(async (path, options) => {
    if (path === '/shared-spaces/access') return { authorized: true };
    if (path === '/shared-spaces?admin=true') return [space];
    if (path === '/shared-spaces/team/members') return [];
    if (path === '/shared-spaces/users') return [];
    if (path === filesPath + '?admin=true' && options.method === 'POST') {
      expect(options.body.get('file').name).toBe(file.name);
      uploaded = true;
    } else if (path === filesPath + '/upload?admin=true' && options.method === 'DELETE') {
      trashed = true;
    } else if (path === filesPath + '/upload/restore?admin=true' && options.method === 'POST') {
      trashed = false;
    } else if (path.startsWith(filesPath + '?admin=true&trash=')) {
      return uploaded && new URLSearchParams(path.split('?')[1]).get('trash') === String(trashed) ? [file] : [];
    } else throw new Error(path);
  });
  await mount(true);
  host.querySelector('.shared-space-row').click();
  await flush();
  expect(button('成员管理').getAttribute('aria-pressed')).toBe('true');
  button('文件').click();
  await flush();
  expect(button('共享空间').getAttribute('aria-pressed')).toBe('true');
  expect(host.textContent).toContain('暂无文件');
  const input = host.querySelector('input[type=file]');
  Object.defineProperty(input, 'files', { value: [new File(['a,b'], file.name)] });
  input.dispatchEvent(new Event('change'));
  await flush();
  expect(host.textContent).toContain(file.name);
  expect(button('下载')).toBeDefined();
  button('移入回收站').click();
  await flush();
  expect(host.textContent).not.toContain(file.name);
  button('回收站').click();
  await flush();
  expect(host.textContent).toContain(file.name);
  button('恢复').click();
  await flush();
  expect(host.textContent).toContain('回收站为空');
  button('文件').click();
  await flush();
  expect(host.textContent).toContain(file.name);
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

test('platform admin sees own usage, can resize and switch users without storage credentials', async () => {
  const gib = 1024 ** 3;
  apiRequest.mockImplementation(async (path, options) => {
    if (path === '/shared-spaces/access') return { authorized: true, platformAdmin: true, userId: 'a', minQuotaBytes: gib / 16 };
    if (path === '/shared-spaces/users') return [{id: 'a', name: 'Alice'}, {id: 'b', name: 'Bob'}];
    if (path === '/shared-spaces/users/a/quota') return { quotaBytes: options.method === 'PUT' ? 4 * gib : 3 * gib, usedBytes: 2 * gib };
    if (path === '/shared-spaces/users/b/quota') return { quotaBytes: gib, usedBytes: 0 };
    return [];
  });
  await mount(true);
  expect(host.textContent).not.toContain('Silo');
  expect(host.textContent).toContain('剩余 1 GiB');
  const input = host.querySelector('input[type=number]');
  const [user, unit] = host.querySelectorAll('select');
  expect(input.value).toBe('3');
  unit.value = 'MiB';
  unit.dispatchEvent(new Event('change'));
  await flush();
  expect(input.value).toBe('3072');
  input.value = '1024';
  input.dispatchEvent(new Event('input'));
  await flush();
  expect(button('保存配额').disabled).toBe(true);
  input.value = '4096';
  input.dispatchEvent(new Event('input'));
  await flush();
  button('保存配额').click();
  await flush();
  expect(apiRequest).toHaveBeenCalledWith('/shared-spaces/users/a/quota', expect.objectContaining({
    method: 'PUT', body: JSON.stringify({ quotaBytes: 4 * gib }),
  }));
  expect(host.textContent).toContain('剩余 2 GiB');
  user.value = 'b';
  user.dispatchEvent(new Event('change'));
  await flush();
  expect(host.textContent).toContain('剩余 1 GiB');
});
