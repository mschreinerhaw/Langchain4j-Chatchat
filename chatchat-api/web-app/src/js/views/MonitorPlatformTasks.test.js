// @vitest-environment node
import {readFileSync} from 'node:fs';
import {JSDOM} from 'jsdom';
import {expect, it, vi} from 'vitest';

const monitorFile = file => readFileSync(
  new URL(`../../../../src/main/resources/coding-monitor/${file}`, import.meta.url), 'utf8');

it('opens historical and failed platform tasks from the monitor and reads authorized details', async () => {
  const finished = {taskId: 'finished', question: '普通问答', canonicalState: 'SUCCEEDED',
    createTime: '2026-12-09T02:00:00Z', finishedAt: '2026-12-09T02:00:01Z'};
  const failed = {...finished, taskId: 'failed', question: '被拒绝的业务任务',
    canonicalState: 'FAILED', errorMessage: '当前账号无权访问所需数据'};
  const dom = new JSDOM(monitorFile('index.html'), {
    url: 'http://localhost/monitor/', runScripts: 'outside-only',
  });
  const {window} = dom;
  const $ = id => window.document.getElementById(id);
  window.sessionStorage.setItem('runtime-coding-monitor-session', 'test-session');
  window.fetch = vi.fn(async value => {
    const url = new URL(value, window.location.origin);
    let data;
    switch (url.pathname) {
      case '/api/v1/enterprise/auth/me':
        data = {tenantId: 'authorized-tenant', username: 'tester'};
        break;
      case '/api/v1/agent/tasks/page':
        expect(url.searchParams.get('tenantId')).toBe('authorized-tenant');
        data = {items: url.searchParams.get('page')==='1' ? [finished] : [failed], total: 2,
          page: Number(url.searchParams.get('page')), totalPages: 2};
        break;
      case '/api/v1/agent/tasks/finished':
        data = {...finished, lastEventSequence: 1, answerSummary: '模型回答'};
        break;
      case '/api/v1/agent/tasks/failed':
        data = {...failed, lastEventSequence: 0};
        break;
      case '/api/v1/agent/tasks/finished/events':
        data = [{sequence: 1, type: 'COMPLETE', payload: JSON.stringify({runtimeTaskRouting: {
          executionEngine: 'MODEL_GATEWAY', taskRoute: {type: 'CHAT', reason: 'DIRECT_MODEL'},
          modelReceipt: {model: 'actual-model', requestCount: 1, usage: {totalTokens: 42}},
        }})}];
        break;
      case '/api/v1/agent/tasks/failed/events':
        data = [];
        break;
      default:
        throw new Error(`Unexpected URL ${url.pathname}`);
    }
    return {ok: true, json: async () => ({code: 200, data})};
  });
  try {
    window.eval(monitorFile('app.js'));
    await vi.waitFor(() => expect($('platform-task-rows').textContent).toContain('普通问答'));
    const stat = name => $('page-stats').querySelector('.' + name);
    expect(stat('all').querySelector('strong').textContent).toBe('1');
    expect($('result-count').textContent).toContain('2');
    expect(stat('success').querySelector('strong').textContent).toBe('1');
    stat('attention').click();
    expect($('platform-task-empty').hidden).toBe(false);
    expect($('platform-task-rows').children).toHaveLength(0);
    stat('all').click();
    expect($('platform-task-rows').querySelector('.state-success').textContent).toBe('已完成');
    $('platform-task-rows').querySelector('button').click();
    await vi.waitFor(() => expect($('platform-task-overview').textContent).toContain('直接调用模型'));
    expect($('platform-task-overview').textContent).toContain('actual-model');
    expect($('platform-task-overview').textContent).not.toContain('未记录');
    expect($('platform-task-overview').textContent).toContain('42');
    expect($('platform-task-overview').textContent).toContain('模型回答');
    expect($('platform-task-timeline').open).toBe(false);

    $('platform-task-back').click();
    await vi.waitFor(() => expect($('list').hidden).toBe(false));
    $('platform-task-next').click();
    await vi.waitFor(() => expect($('platform-task-rows').textContent).toContain(failed.question));
    $('platform-task-rows').querySelector('button').click();
    await vi.waitFor(() => expect($('platform-task-overview').textContent).toContain(failed.errorMessage));
  } finally {
    window.close();
  }
});
