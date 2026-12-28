// @vitest-environment jsdom

import MarkdownIt from "markdown-it";
import { Blob as NodeBlob } from 'node:buffer';
import { createApp, h, nextTick, reactive } from 'vue';
import ChatMessageListVue from '../../components/ChatMessageList.vue';
import ChatAssistantView, { finalizeExecutionUi, mergeExecutionSteps } from '../views/ChatAssistantView';
import { describe, expect, it, vi } from "vitest";
import ChatMessageList, {splitNextAnalysis} from "./ChatMessageList.js";
import { renderArtifactHtml, renderArtifactMarkdownHtml } from "../ui-artifact/registry.js";

const markdown = new MarkdownIt({ breaks: true });
const methods = ChatMessageList.methods;

it('keeps live browser feedback scoped to its task and run', () => {
  const browserView = { system:'Portal', history:[{ at:1, action:'login', status:'OPEN_REQUIRED' }] };
  const result = { browserView, taskId:'a', runId:'first', terminal:false };
  const ctx = { liveResults:new Map([['m',result]]), liveResultsTarget:()=>({ taskId:'a', runId:'first' }) };
  const read = () => methods.browserViews.call(ctx, { id:'m' });
  expect(read()[0].history[0].status).toBe('需要先打开系统');
  browserView.history[0]={action:'login',status:'LOGIN_FAILED',reason:'LOGIN_POLICY_BLOCKED',at:1};
  expect(read()[0].history[0].status).toContain('访问策略拦截');
  browserView.history[0]={action:'click',target:'导出表格',status:'RUNNING',at:1};
  expect(read()[0].history[0]).toMatchObject({action:'点击控件「导出表格」',status:'进行中'});
  browserView.history[0]={action:'login',status:'LOGIN_FAILED',at:1};
  browserView.history[0].reason='unsafe upstream detail';
  expect(read()[0].history[0].status).toBe('登录失败');
  result.runId='second';
  expect(read()).toEqual([]);
  result.runId='first';
  result.taskId='b';
  expect(read()).toEqual([]);
});

it('groups current conversation files newest message first and preserves the matching report descriptor', () => {
  const messages = [{id:'old'}, {id:'recent'}, {id:'pending'}];
  const version = {entryFileId:'new-file'};
  const state = {
    messages,
    liveResults: new Map([['old',{}], ['recent',{htmlVersions:[version]}], ['outside',{}]]),
    archivedResultFiles: message => message.id === 'recent' ? [{id:'new-file'}] : [{id:'new-file'},{id:'old-file'}]
  };
  const files = ChatMessageList.computed.conversationFiles.call(state);
  expect(files.map(file=>file.id)).toEqual(['new-file','old-file']);
  expect(files[0].report).toBe(version);
  expect(files[0].message).toBe(messages[1]);
  expect(messages[0].id).toBe('old');
});

it('shows only verified script metadata from the same finished run and task', () => {
  const file = { id:'a'.repeat(64), sha256:'b'.repeat(64), sourceRef:'browser-export:selection',
    fileName:'数据.sql', taskId:'task', runId:'run' };
  const result = { taskId:'task', runId:'run', terminal:true, browserExports:[
    file, {...file, taskId:'other'}, {...file, runId:'other'}, {...file, fileName:'../unsafe.sql'},
    {...file, fileName:'unsafe.exe'}, {...file, sourceRef:'other'}, {...file, sha256:''}
  ] };
  const state = { liveResultsTarget: () => result, liveResults:new Map([['msg', result]]) };
  const list = () => ChatMessageList.methods.browserExports.call(state, { id:'msg' });
  expect(list()).toEqual([file]);
  result.terminal = false;
  expect(list()).toEqual([]);
});

it('reopens inline Markdown charts through the authorized delivery API and ignores foreign references', async () => {
  const taskId = 'native-' + 'a'.repeat(64);
  const runId = 'chart-run';
  const makeFile = (id, path, contentType, size) => ({
    id: id.repeat(64), sourceRef: 'coding-node:version:' + path, kind: 'ARTIFACT',
    state: 'AVAILABLE', taskId, runId, contentType, size, fileName: path.split('/').at(-1)
  });
  const png = new NodeBlob([Buffer.from(
    'iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jWfcAAAAASUVORK5CYII=', 'base64'
  )]);
  const first = makeFile('b', 'output/report/charts/trend.png', 'image/png', png.size);
  const second = makeFile('c', 'output/chart/start.png', 'image/png', png.size);
  const extra = makeFile('f', 'output/chart/extra.png', 'application/octet-stream', png.size);
  const foreign = { ...makeFile('d', 'output/chart/foreign.png', 'image/png', png.size), runId: 'another-run' };
  const entry = makeFile('e', 'output/report/report.md', 'text/markdown', 256);
  const message = { id: 'image-report', role: 'assistant', status: 'completed', executionTerminal: true,
    content: '# Report\n\n![Trend](./charts/trend.png)\n\n![Start](../chart/start.png)'
      + '\n\n![Foreign](../chart/foreign.png) ![External](https://outside.invalid/image.png)',
    steps: [{ openCodeActivity: { taskId, runId, stage: 'ANALYZE' } }] };
  const fetch = vi.fn(async path => ({
    ok: true,
    headers: new Headers({ 'Content-Type': path.endsWith('/content?preview=true') ? 'image/png' : 'application/json' }),
    json: async () => ({ code: 200, data: { terminal: true, files: [], archivedFiles: [entry, first, second, extra, foreign] } }),
    blob: async () => png
  }));
  vi.stubGlobal('fetch', fetch);
  const create = vi.fn().mockReturnValueOnce('blob:trend').mockReturnValueOnce('blob:start').mockReturnValueOnce('blob:extra');
  const revoke = vi.fn();
  const originalUrl = globalThis.URL;
  class TestURL extends originalUrl {}
  TestURL.createObjectURL = create;
  TestURL.revokeObjectURL = revoke;
  vi.stubGlobal('URL', TestURL);
  const host = document.createElement('div');
  const app = createApp(ChatMessageListVue, { messages: [message] });
  try {
    const component = app.mount(host);
    expect(host.querySelector('.message-delivery-content img')).toBeNull();
    await component.refreshLiveResults();
    await vi.waitFor(() => expect([...host.querySelectorAll('.message-delivery-content img')]
      .map(image => [image.alt, image.getAttribute('src')])).toEqual([
      ['Trend', 'blob:trend'], ['Start', 'blob:start'], ['extra.png', 'blob:extra']
    ]));
    const paths = fetch.mock.calls.map(([path]) => path).filter(path => path.endsWith('/content?preview=true'));
    expect(paths).toEqual([first, second, extra].map(file => expect.stringContaining(
      `/runs/${runId}/${taskId}/delivery/${file.id}/content?preview=true`)));
    expect(host.textContent).toContain('Foreign');
    expect(host.textContent).toContain('External');
    await component.refreshLiveResults();
    expect(create).toHaveBeenCalledTimes(3);
  } finally {
    app.unmount();
    expect(revoke.mock.calls.flat()).toEqual(['blob:trend', 'blob:start', 'blob:extra']);
    vi.unstubAllGlobals();
  }
});

it('reopens authorized archived outputs for a failed native turn with a final summary', async () => {
  const taskId = 'native-' + 'a'.repeat(64);
  const runId = 'checked-run';
  const artifact = {id:'b'.repeat(64), kind:'ARTIFACT', state:'AVAILABLE', taskId, runId,
    fileName:'report.md', contentType:'text/markdown'};
  const message = {id:'failed-run', role:'assistant', status:'failed', executionTerminal:true,
    content:'The run stopped.', steps:[{openCodeActivity:{taskId, runId, stage:'ANALYZE'}}]};
  const fetch = vi.fn(async () => ({
    ok:true, headers:new Headers(), json:async () => ({code:200,data:{terminal:true,files:[],
      archivedFiles:[artifact,{...artifact,id:'c'.repeat(64),runId:'foreign-run',fileName:'foreign.md'}]}})
  }));
  vi.stubGlobal('fetch',fetch);
  const host=document.createElement('div');
  const app=createApp(ChatMessageListVue,{messages:[message]});
  try {
    const component=app.mount(host);
    await component.refreshLiveResults();
    await nextTick();
    expect(host.querySelector('.files-drawer').textContent).toContain('report.md');
    expect(host.querySelector('.files-drawer').textContent).not.toContain('foreign.md');
    expect(host.querySelector('.chat-live-results')).toBeNull();
    expect(fetch.mock.calls.some(([path])=>path.endsWith(`/runs/${runId}/${taskId}/live-results`))).toBe(true);
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('replaces a persisted report-contract error with the completed task report', async () => {
  const taskId = 'temporal-native-' + 'a'.repeat(64);
  const message = {id:'report-recovery',role:'assistant',status:'failed',executionTerminal:true,
    content:'Primary Coding report is empty',
    steps:[{openCodeActivity:{taskId,runId:'run',stage:'ANALYZE'}}]};
  vi.stubGlobal('fetch', vi.fn(async () => ({
    ok:true, headers:new Headers(), json:async () => ({code:200,data:{terminal:true,
      archivedReportMarkdown:'# Archived report',finalText:'Native response',files:[],archivedFiles:[]}})
  })));
  const host=document.createElement('div');
  const app=createApp(ChatMessageListVue,{messages:[message]});
  try {
    await app.mount(host).refreshLiveResults();
    await nextTick();
    expect(host.querySelector('.native-recovered-answer h1')?.textContent).toBe('Archived report');
    expect(host.textContent).not.toContain('Primary Coding report is empty');
    expect(host.textContent).not.toContain('Native response');
    expect(host.querySelectorAll('.native-recovered-answer')).toHaveLength(1);
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('defaults to the newest distinct authorized HTML and switches only on demand',async()=>{
  const taskId='native-'+'a'.repeat(64);
  const message={id:'versions',role:'assistant',status:'completed',executionTerminal:true,content:'Summary',
    steps:[{openCodeActivity:{taskId,runId:'run',stage:'ANALYZE'}}]};
  const file=(letter,createdAt)=>({id:letter.repeat(64),taskId,runId:'run',kind:'ARTIFACT',state:'AVAILABLE',size:512,
    sourceRef:'coding-node:v1:output/'+letter+'.html',fileName:letter+'.html',createdAt,sha256:letter.repeat(64)});
  const older=file('e',1), latest=file('a',3);
  const fetch=vi.fn(async path=>path.endsWith('/report-bundle') ? {ok:false,status:404} : ({
    ok:true,headers:new Headers(),json:async()=>({code:200,data:{terminal:true,files:[],
      archivedFiles:[older,latest,{...file('b',2),sha256:latest.sha256},{...file('c',4),runId:'other'},
        {...file('d',5),state:'DELETED'}],
      archivedHtmlReport:{entryFileId:older.id,entryPath:'output/e.html',taskId,runId:'run'}}})
  }));
  vi.stubGlobal('fetch',fetch);
  const host=document.createElement('div');
  const app=createApp(ChatMessageListVue,{messages:[message]});
  try{
    await app.mount(host).refreshLiveResults();
    await vi.waitFor(()=>expect(host.querySelector('.report-versions select')?.value).toBe(latest.id));
    const select=host.querySelector('.report-versions select');
    expect(select.options.length).toBe(2);
    expect(fetch.mock.calls.some(([url])=>url.includes(older.id))).toBe(false);
    select.value=older.id;
    select.dispatchEvent(new Event('change'));
    await vi.waitFor(()=>expect(fetch.mock.calls.some(([url])=>url.includes(older.id+'/report-bundle'))).toBe(true));
    expect(select.value).toBe(older.id);
  }finally{app.unmount();vi.unstubAllGlobals();}
});

it('opens an authorized HTML bundle before registered notes and does not fetch JSON when Markdown is available', async () => {
  const taskId = 'native-' + 'a'.repeat(64);
  const message = {id:'registered-notes', role:'assistant', status:'completed', executionTerminal:true,
    content:'Registered notes', steps:[{openCodeActivity:{taskId,runId:'run',stage:'ANALYZE'}}]};
  const file = {id:'c'.repeat(64),taskId,runId:'run',kind:'ARTIFACT',state:'AVAILABLE',fileName:'data.json'};
  const fetch = vi.fn(async path => path.endsWith('/report-bundle') ? {ok:false,status:404} : ({
    ok:true,headers:new Headers(),json:async()=>({code:200,data:{terminal:true,files:[],archivedFiles:[file],
      archivedPresentationFallback:false,archivedJsonFileId:file.id,
      archivedHtmlReport:{entryFileId:'b'.repeat(64),entryPath:'output/page.html',taskId,runId:'run'},
      archivedReportMarkdown:'# Supporting notes',finalText:'Native answer'}})
  }));
  vi.stubGlobal('fetch', fetch);
  const host=document.createElement('div');
  const app=createApp(ChatMessageListVue,{messages:[message]});
  try {
    await app.mount(host).refreshLiveResults();
    await vi.waitFor(() => expect(host.querySelector('.html-report-viewer .native-recovered-answer h1')?.textContent)
      .toBe('Supporting notes'));
    expect(fetch.mock.calls.some(([path]) => path.endsWith('/content?preview=true'))).toBe(false);
    expect(host.textContent).not.toContain('Native answer');
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('tries the authorized HTML first and falls back to Markdown when its bundle is unavailable', async () => {
  const taskId = 'native-' + 'a'.repeat(64);
  const fileId = 'b'.repeat(64);
  const message = {id:'html-recovery',role:'assistant',status:'failed',executionTerminal:true,
    content:'Primary Coding report is empty',steps:[{openCodeActivity:{taskId,runId:'run',stage:'ANALYZE'}}]};
  const fetch = vi.fn(async path => path.endsWith('/report-bundle') ? {ok:false,status:404} : ({
    ok:true,headers:new Headers(),json:async()=>({code:200,data:{terminal:true,files:[],archivedFiles:[],
      archivedHtmlReport:{entryFileId:fileId,entryPath:'output/arbitrary.html',taskId,runId:'run'},
      archivedReportMarkdown:'# Markdown fallback',finalText:'Original native reply'}})
  }));
  vi.stubGlobal('fetch',fetch);
  const host=document.createElement('div');
  const app=createApp(ChatMessageListVue,{messages:[message]});
  try {
    await app.mount(host).refreshLiveResults();
    await vi.waitFor(() => expect(host.querySelector('.html-report-viewer .native-recovered-answer h1')?.textContent)
      .toBe('Markdown fallback'));
    expect(fetch.mock.calls.some(([path])=>path.endsWith('/'+fileId+'/report-bundle'))).toBe(true);
    expect(host.textContent).not.toContain('Original native reply');
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('presents recovered JSON of any basename before the native reply', async () => {
  const taskId = 'native-' + 'a'.repeat(64);
  const file = {id:'b'.repeat(64),taskId,runId:'run',kind:'ARTIFACT',state:'AVAILABLE',fileName:'metrics.json'};
  const message = {id:'json-recovery-order',role:'assistant',status:'completed',executionTerminal:true,
    content:'Original native reply',steps:[{openCodeActivity:{taskId,runId:'run',stage:'ANALYZE'}}]};
  const source='{"records":42}';
  vi.stubGlobal('fetch',vi.fn(async path=>({
    ok:true,headers:new Headers({'Content-Type':path.endsWith('/content?preview=true')?'text/plain':'application/json'}),
    json:async()=>({code:200,data:{terminal:true,files:[],archivedFiles:[file],archivedPresentationFallback:true,
      archivedJsonFileId:file.id,finalText:message.content}}),
    blob:async()=>({size:source.length,text:async()=>source})
  })));
  const host=document.createElement('div');
  const app=createApp(ChatMessageListVue,{messages:[message]});
  try {
    await app.mount(host).refreshLiveResults();
    await vi.waitFor(()=>expect(host.querySelector('.message-delivery-content .json-result dd')?.textContent).toBe('42'));
    expect(host.textContent).not.toContain('Original native reply');
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('automatically renders the authorized result.json alongside the final answer', async () => {
  const taskId = 'native-' + 'a'.repeat(64);
  const runId = 'json-run';
  const artifact = {id:'b'.repeat(64), kind:'ARTIFACT', state:'AVAILABLE', taskId, runId,
    fileName:'result.json', contentType:'application/json'};
  const message = {id:'json-result', role:'assistant', status:'completed', executionTerminal:true,
    content:'Final answer', steps:[{openCodeActivity:{taskId, runId, stage:'ANALYZE'}}]};
  const original = '{"count":9007199254740993,"decimal":0.1234567890123456789,"items":[{"name":"<img src=x>"}]}';
  const fetch = vi.fn(async path => ({
    ok:true, headers:new Headers({'Content-Type':path.endsWith('/content?preview=true') ? 'text/plain' : 'application/json'}),
    json:async () => ({code:200,data:{terminal:true,files:[],archivedFiles:[
      artifact, {...artifact,id:'c'.repeat(64),fileName:'report.md'},
      {...artifact,id:'d'.repeat(64),runId:'foreign',fileName:'foreign.json'}
    ]}}),
    blob:async () => ({size:original.length,text:async () => original})
  }));
  vi.stubGlobal('fetch', fetch);
  const host = document.createElement('div');
  const app = createApp(ChatMessageListVue, {messages:[message]});
  try {
    const component = app.mount(host);
    await component.refreshLiveResults();
    await nextTick();
    expect(component.archivedResultItems(message)).toEqual([artifact]);
    await vi.waitFor(() => expect(host.querySelector('.json-result')).not.toBeNull());
    const supportsNumberSource = JSON.parse('1', (_key, _value, context) => context?.source) === '1';
    if (supportsNumberSource) {
      const fields = [...host.querySelectorAll('.json-result .json-entry')];
      const value = key => fields.find(row => row.querySelector('dt').textContent === key).querySelector('dd');
      expect(value('count').textContent).toBe('9007199254740993');
      expect(value('decimal').textContent).toBe('0.1234567890123456789');
      const array = value('items').querySelector('details');
      array.open = true;
      array.dispatchEvent(new Event('toggle'));
      await nextTick();
      const record = array.querySelector('dd details');
      record.open = true;
      record.dispatchEvent(new Event('toggle'));
      await nextTick();
      expect(record.querySelector('dd').textContent).toBe('<img src=x>');
    } else {
      expect(host.querySelector('.json-result [role="status"]')).not.toBeNull();
    }
    expect(host.querySelector('.json-result img')).toBeNull();
    const results = host.querySelector('.chat-archived-results');
    expect(results.textContent).not.toMatch(/result\.json|个字段|查看 JSON 原文|下载/);
    expect(results.querySelector('ul, pre')).toBeNull();
    expect(host.textContent).toContain('Final answer');
    expect(fetch.mock.calls.some(([path]) => path.endsWith('/delivery/' + artifact.id + '/content?preview=true'))).toBe(true);
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it.each(['native-text', 'json-only', 'native-text-with-json', 'malformed-json', 'markdown-result', 'markdown-with-native'])('recovers a terminal %s delivery when the conversation has no answer', async (kind) => {
  const taskId = 'temporal-native-' + 'a'.repeat(64);
  const runId = 'run';
  const file = {id:'b'.repeat(64), kind:'ARTIFACT', state:'AVAILABLE', taskId, runId, fileName:'result.json'};
  const message = reactive({id:'terminal', role:'assistant', status:'empty', executionTerminal:true,
    steps:[{eventId:'final-turn', payload:{metadata:{openCode:true, taskId, runId, nodeType:'DATA_ANALYSIS',
      workerActivity:{nativeEventType:'turn.completed'}}}}]});
  const jsonOnly = ['json-only','malformed-json','markdown-result'].includes(kind);
  const hasMarkdown = ['markdown-result','markdown-with-native'].includes(kind);
  const archived = kind === 'native-text' ? [] : [file];
  const original = kind === 'malformed-json' ? '{"rows":'
    : hasMarkdown ? JSON.stringify({reportMarkdown:'# Snapshot\n\n**Three rows**',
      ...(kind === 'markdown-with-native' ? {rows:3} : {})}) : '{"rows":3}';
  const fetch = vi.fn(async path => ({
    ok:true, headers:new Headers({'Content-Type':path.endsWith('/content?preview=true') ? 'text/plain' : 'application/json'}),
    json:async () => ({code:200,data:{terminal:true,archivedFiles:archived,
      finalText:jsonOnly ? '' : kind === 'markdown-with-native'
        ? '## Snapshot\n\nThree rows' : '## Finished with OpenCode'}}),
    blob:async () => ({size:original.length,text:async () => original})
  }));
  vi.stubGlobal('fetch', fetch);
  const host = document.createElement('div');
  const app = createApp(ChatMessageListVue, {messages:[message]});
  try {
    const component = app.mount(host);
    await component.refreshLiveResults();
    await vi.waitFor(() => {
      if (kind === 'malformed-json') {
        expect(host.querySelector('.json-result [role="status"]')?.textContent).toBe('暂时无法显示分析数据。');
      } else if (hasMarkdown) {
        expect(host.querySelector('.archived-result-markdown h1')?.textContent).toBe('Snapshot');
        expect(host.querySelector('.archived-result-markdown strong')?.textContent).toBe('Three rows');
        expect(host.querySelector('.native-recovered-answer')).toBeNull();
        expect(host.textContent).not.toContain('reportMarkdown');
      } else if (jsonOnly) {
        expect(host.querySelector('.json-result dt')?.textContent).toBe('rows');
        expect(host.querySelector('.json-result dd')?.textContent).toBe('3');
      } else {
        expect(host.querySelector('.native-recovered-answer')?.textContent).toBe('Finished with OpenCode\n');
      }
    });
    if (kind === 'native-text-with-json') {
      await vi.waitFor(() => expect(host.querySelector('.json-result dt')?.textContent).toBe('rows'));
      expect(host.querySelector('.json-result dd').textContent).toBe('3');
      expect(component.archivedResultItems(message)).toEqual([file]);
    }
    if (kind === 'malformed-json') {
      expect(host.querySelector('.json-result pre')).toBeNull();
      expect(host.querySelector('.json-result').textContent).not.toContain(original);
      expect(component.archivedResultItems(message)).toEqual([file]);
    }
    message.content = 'Published answer';
    await nextTick();
    expect(host.querySelector('.native-recovered-answer')).toBeNull();
    expect(host.querySelector('.archived-result-markdown')).toBeNull();
    expect(host.textContent).toContain('Published answer');
    if (kind === 'markdown-with-native') {
      expect(host.querySelector('.json-result dd').textContent).toBe('3');
    }
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('reopens a historical attachment in the conversation with an authorized partial preview', async () => {
  const id = 'a'.repeat(64);
  const message = { id:'file-message', role:'user', content:'Analyze this\n\n附件：sample.csv',
    memoryContext:{userAssetFiles:[{id,name:'sample.csv',size:15}]} };
  const previewFetch = vi.fn(async () => ({
    ok:true, headers:new Headers({'Content-Type':'application/octet-stream'}),
    blob:async()=>({slice:()=>({text:async()=> 'Name,Amount\nItem,0123'})})
  }));
  vi.stubGlobal('fetch', previewFetch);
  const host = document.createElement('div');
  const app = createApp(ChatMessageListVue, {messages:[message]});
  try {
    app.mount(host);
    expect(host.querySelector('.chat-attachment-icon[data-type="csv"] svg')).not.toBeNull();
    expect(host.textContent).toContain('Analyze this');
    expect(host.textContent).not.toContain('附件：sample.csv');
    host.querySelector('button[aria-label="预览 sample.csv"]').click();
    await vi.waitFor(() => expect(document.querySelector('dialog[open] tbody')?.textContent).toContain('0123'));
    expect(previewFetch.mock.calls.some(([url]) => url.endsWith('/interactions/user-assets/' + id + '/content'))).toBe(true);
    document.querySelector('button[aria-label="关闭预览"]').click();
    await nextTick();
    expect(document.querySelector('dialog[open]')).toBeNull();
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it.each(['# Native final answer', ''])('renders published Markdown without loading a duplicate artifact (%j)', (content) => {
  const message = {id:'published',role:'assistant',status:'completed',content,
    uiResponse:{answer:'# Native final answer',uiArtifact:{artifactId:'auxiliary',renderMode:'markdown'}}};
  const host = document.createElement('div');
  const app = createApp(ChatMessageListVue,{messages:[message]});
  try {
    app.mount(host);
    expect(host.querySelector('.message-delivery-content h1').textContent).toBe('Native final answer');
    expect(host.querySelector('.enterprise-ui-artifact')).toBeNull();
  } finally {
    app.unmount();
  }
});

it('keeps live output on stop and recovers the native answer from cancelled history', async () => {
  const taskId = 'temporal-native-' + 'b'.repeat(64);
  const message = reactive({id:'stopped', role:'assistant', status:'running', streaming:true,
    steps:[{openCodeActivity:{taskId, runId:'run', stage:'ANALYZE'}}]});
  let result = {stdout:['rows: 42'],files:[{kind:'md',path:'output/report/test.md',content:'# Draft'}]};
  vi.stubGlobal('fetch',vi.fn(async () => ({
    ok:true,headers:new Headers(),json:async () => ({code:200,data:result})
  })));
  const host = document.createElement('div');
  const app = createApp(ChatMessageListVue,{messages:[message]});
  try {
    const component = app.mount(host);
    await component.refreshLiveResults();
    Object.assign(message,{status:'cancelled',executionTerminal:true,streaming:false,content:'当前任务已取消。'});
    result = {terminal:true,stdout:[],files:[]};
    await component.refreshLiveResults();
    await nextTick();
    expect(host.querySelector('.chat-live-results pre').textContent).toBe('rows: 42');
    expect(host.querySelector('.chat-live-results h1').textContent).toBe('Draft');
    expect(host.querySelector('.chat-stop-notice')).toBeTruthy();
    expect(host.textContent).not.toContain('当前任务已取消。');
    component.liveResults.clear();
    result = {terminal:true,stdout:['rows: 42'],files:[],finalText:'## Regional totals'};
    await component.refreshLiveResults();
    await nextTick();
    expect(host.querySelector('.native-recovered-answer').textContent).toContain('Regional totals');
    message.steps[0].openCodeActivity.runId = 'different';
    await nextTick();
    expect(host.querySelector('.chat-live-results')).toBeNull();
    expect(host.querySelector('.native-recovered-answer')).toBeNull();
  } finally { app.unmount(); vi.unstubAllGlobals(); }
});

it('displays stdout before report files, updates the same file, and removes previews when the answer arrives', async () => {
  const task = 'temporal-native-' + 'a'.repeat(64);
  const message = reactive({id:'live-result', role:'assistant', status:'running', streaming:true, steps:[{
    openCodeActivity:{taskId:task, runId:'run-id', stage:'ANALYZE', label:'tool', id:'receipt'}
  }]});
  let result={stdout:['rows: 42'],files:[]};
  const fetch = vi.fn(async path => ({
    ok: true, headers: new Headers(), json: async () => ({code:200,data:path.endsWith('/live-results') ? result : {}})
  }));
  vi.stubGlobal('fetch',fetch);
  const host=document.createElement('div');
  const app=createApp(ChatMessageListVue,{messages:[message]});
  try {
    const component=app.mount(host);
    await component.refreshLiveResults();
    await nextTick();
    expect(fetch.mock.calls.some(([path])=>path.endsWith(`/runs/run-id/${task}/live-results`))).toBe(true);
    expect(host.querySelector('.chat-live-results pre').textContent).toBe('rows: 42');
    result={...result,files:[
      {path:'output/report/report.md',kind:'md',content:'# Ready now\n\n![Live chart](../chart/live.png)'},
      {path:'output/chart/live.png',kind:'png',sha256:'test-digest',content:'AA=='}
    ]};
    await component.refreshLiveResults();
    await nextTick();
    expect(host.querySelector('.chat-live-results h1').textContent).toBe('Ready now');
    expect(host.querySelector('.chat-live-results img[alt="Live chart"]')?.getAttribute('src'))
      .toBe('data:image/png;base64,AA==');
    expect(host.querySelectorAll('.chat-live-results img')).toHaveLength(1);
    result={...result,files:[{...result.files[0],content:'# Updated'}]};
    await component.refreshLiveResults();
    await nextTick();
    expect([...host.querySelectorAll('.chat-live-results h1')].map(el=>el.textContent)).toEqual(['Updated']);
    result={...result,files:[{path:'output/report/report.html',kind:'html',
      content:'<h1>HTML ready</h1><script>fetch("https://outside.invalid")</script><img src="https://outside.invalid/chart.png"><img src="../chart/local.png">'},
      {path:'output/chart/local.png',kind:'png',content:'AA=='},
      {path:'output/chart/copy.png',kind:'png',content:'AA=='},
      {path:'output/chart/other.png',kind:'png',content:'AQ=='}
    ]};
    await component.refreshLiveResults();
    await nextTick();
    const preview=host.querySelector('.chat-live-results iframe');
    expect(preview.getAttribute('sandbox')).toBe('');
    expect(preview.getAttribute('srcdoc')).toContain('data:image/png;base64,AA==');
    expect([...host.querySelectorAll('.chat-live-results img')].map(img=>img.alt)).toEqual(['other.png']);
    expect(preview.getAttribute('srcdoc')).toContain('<h1>HTML ready</h1>');
    expect(preview.getAttribute('srcdoc')).not.toMatch(/<script|outside\.invalid/);
    message.content='Final answer';
    await nextTick();
    expect(host.querySelector('.chat-live-results iframe')).not.toBeNull();
    Object.assign(message, {streaming:false, status:'completed'});
    await nextTick();
    expect(host.querySelector('.chat-live-results')).toBeNull();
    expect(host.textContent).toContain('Final answer');
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('shows an active native question after refresh and submits the answer to the same task', async () => {
  const task = 'temporal-native-' + 'b'.repeat(64);
  const message = reactive({id:'native-question',role:'assistant',status:'running',streaming:true,
    content:'Interim findings are available.',steps:[{
    openCodeActivity:{taskId:task,runId:'run-id',stage:'ANALYZE',label:'tool',id:'receipt'}
  }]});
  const question = {id:'frm_period',fields:[{key:'q0',title:'Period',description:'Which period?',
    type:'string',options:[{value:'Morning',label:'Morning'}]}]};
  let questions = [question];
  const fetch = vi.fn(async (path,request) => {
    const submission = path.endsWith('/questions');
    if (submission) questions = [];
    return {ok:true,headers:new Headers(),json:async()=>({code:200,data:submission
      ? {id:question.id,status:'ANSWERED'} : {stdout:[],files:[],questions}})};
  });
  vi.stubGlobal('fetch',fetch);
  const host = document.createElement('div');
  const app = createApp(ChatMessageListVue,{messages:[message]});
  try {
    const component = app.mount(host);
    await component.refreshLiveResults();
    await nextTick();
    const form = host.querySelector('.chat-native-question');
    expect(form.textContent).toContain('Which period?');
    const field = form.querySelector('input[type=text]');
    field.value = 'Yesterday';
    field.dispatchEvent(new Event('input'));
    await nextTick();
    expect(form.querySelector('button[type=submit]').disabled).toBe(false);
    form.dispatchEvent(new Event('submit',{cancelable:true}));
    await vi.waitFor(() => expect(host.querySelector('.chat-native-question')).toBeNull());
    const [path,request] = fetch.mock.calls.find(([path])=>path.endsWith('/questions'));
    expect(path).toContain('/runs/run-id/'+task+'/questions');
    expect(JSON.parse(request.body)).toEqual({id:question.id,dismiss:false,answer:{q0:'Yesterday'}});
  } finally {
    app.unmount();
    vi.unstubAllGlobals();
  }
});

it('submits a required clarification and renders the server state after replay', async () => {
  const base = {id:'input-answer', taskId:'task', role:'assistant', status:'running'};
  const interaction = { schemaVersion:'1.0', type:'TEXT_INPUT', title:'请选择要检查的时间范围',
    interactionId:'interaction-id', revision:1 };
  const receipt = (sequence, state) => ({
    eventId:`form-${sequence}`, sequence, type:'STAGE_OUTPUT', attemptId:'attempt',
    payload:{stage:'PLAN', section:'interpretation-interaction', interaction:{...interaction,state}}
  });
  const message = reactive({...base, executionSnapshot:{attemptId:'attempt'}, steps:mergeExecutionSteps([], [receipt(1,'OPEN')])});
  const emitted = vi.fn();
  const host = document.createElement('div');
  const app = createApp({render:() => h(ChatMessageListVue, {messages:[message],onInteractionResponse:emitted})});
  try {
    app.mount(host);
    await nextTick();
    const form = host.querySelector('.chat-stage-input-form');
    form.elements.value.value = '本月';
    form.dispatchEvent(new Event('submit',{cancelable:true}));
    expect(emitted).toHaveBeenCalledWith(expect.objectContaining({value:'本月',requestId:expect.stringMatching(/^[a-f0-9]{32}$/)}));
    message.steps = mergeExecutionSteps(message.steps, [receipt(2,'RESPONDED')]);
    await nextTick();
    expect(host.querySelector('.chat-stage-input-form')).toBeNull();
    expect(host.textContent).toContain('已接收，等待应用');
    message.steps = mergeExecutionSteps(message.steps, [receipt(3,'APPLIED')]);
    await nextTick();
    expect(host.textContent).toContain('补充要求已应用');
  } finally {
    app.unmount();
  }
});

it('renders a persisted informational interaction as inert text without opening confirmation', async () => {
  const interaction = {schemaVersion:'1.0', type:'INFORMATION', title:'建议分析方向',
    items:[{label:'比较方案', description:'<img src=x onerror=alert(1)>'}],
    expectedDeliverables:['决策摘要']};
  const steps = mergeExecutionSteps([], [{eventId:'card', sequence:1, type:'STAGE_OUTPUT', attemptId:'attempt',
    payload:{stage:'PLAN', section:'interpretation-interaction', interaction}}]);
  const message = {id:'answer', role:'assistant', status:'completed', executionTerminal:true,
    executionSnapshot:{attemptId:'attempt'}, steps};
  const host = document.createElement('div');
  const app = createApp({render:() => h(ChatMessageListVue, {messages:[message]})});
  try {
    app.mount(host);
    await nextTick();
    const card = host.querySelector('.chat-stage-information');
    expect(card.textContent).toContain('比较方案');
    expect(card.textContent).toContain('决策摘要');
    expect(card.textContent).toContain('<img src=x');
    expect(card.querySelector('img')).toBeNull();
    expect(host.querySelector('.chat-stage-confirmation')).toBeNull();
  } finally {
    app.unmount();
  }
});

it('renders live public summaries and native file activity without reopening technical details', async () => {
  const message = reactive({id:'live-public', role:'assistant', streaming:true, status:'running',
    steps:[]});
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages:[message]})});
  const publish = (sequence, phase, text = '') => {
    message.steps = mergeExecutionSteps(message.steps, [{eventId:`progress-${sequence}`,
      sequence, type:'MODEL_PROGRESS', payload:{phase, text}}]);
    return nextTick();
  };
  try {
    app.mount(host);
    await publish(1, 'REQUEST_SENT');
    expect(host.querySelector('.chat-model-progress').textContent).toContain('等待模型开始输出');
    await publish(2, 'PUBLIC_SUMMARY', '已梳理计算规则');
    expect(host.querySelector('.chat-model-summary').textContent).toContain('已梳理计算规则');
    await publish(3, 'NATIVE_PREPARING');
    await publish(4, 'NATIVE_WRITING');
    expect(host.querySelector('.chat-model-progress').textContent).toContain('正在写入文件');
    expect(host.querySelector('.chat-model-summary')).toBeNull();
    expect(host.textContent).not.toContain('技术详情');
  } finally {
    app.unmount();
  }
});

it('streams OpenCode analysis receipts and replaces draft text when the final part arrives', async () => {
  const attemptId = 'attempt-live';
  const message = reactive({id:'native-live', role:'assistant', streaming:true, status:'running',
    executionSnapshot:{attemptId}, steps:[]});
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages:[message]})});
  const receipt = (sequence, normalizedType, fields = {}, owner = attemptId) => ({
    eventId:`native-${sequence}`, sequence, attemptId:owner, type:'RUNTIME_OBSERVATION',
    payload:{metadata:{eventKind:'CODING_TRACE', nodeType:'DATA_ANALYSIS', openCodeAnalysis:true,
      taskId:'analysis-task', eventId:`worker-${sequence}`, workerActivity:{normalizedType,...fields}}}
  });
  const append = async (...events) => {
    message.steps = mergeExecutionSteps(message.steps, events, message.executionSnapshot);
    await nextTick();
  };
  try {
    app.mount(host);
    await append(receipt(1,'TOOL_STARTED',{tool:'read'}), receipt(2,'TOOL_COMPLETED',{tool:'read',rowCount:3}),
      receipt(3,'AGENT_PUBLIC_TEXT_PREVIEW',{publicTextPart:'my-part',publicText:'正在核对三条记录'}),
      receipt(4,'AGENT_PUBLIC_TEXT',{publicText:'旧任务输出'},'another-attempt'));
    const log = host.querySelector('.chat-analysis-live');
    expect(log.closest('article').querySelector('h4').textContent).toBe('数据分析');
    expect(log.textContent).toContain('正在执行工具');
    expect(log.textContent).toContain('返回 3 行');
    expect(log.textContent).not.toContain('正在核对三条记录');
    expect(host.querySelector('.analysis-live-preview').textContent).toContain('正在核对三条记录');
    expect(log.textContent).not.toContain('旧任务输出');
    const shell = receipt(5,'TOOL_COMPLETED',{tool:'shell',exitCode:0,resultBytes:32,
      publicShellOutput:'rows: 3\n<script>literal</script>',shellOutputTruncated:true});
    await append(shell);
    const shellOutput = log.querySelector('.chat-analysis-shell-output');
    expect(shellOutput.textContent).toBe('rows: 3\n<script>literal</script>');
    expect(shellOutput.querySelector('script')).toBeNull();
    expect(log.textContent).toContain('shell · 回执');
    expect(log.textContent).toContain('仅显示部分输出');
    const finalizedPart = receipt(6,'AGENT_PUBLIC_TEXT');
    finalizedPart.payload.metadata.analysisOutput = {publicTextPart:'my-part',text:'已核对三条记录 <script>',pending:false};
    await append(finalizedPart);
    const preview = host.querySelector('.analysis-live-preview');
    expect(preview.textContent).not.toContain('正在核对三条记录');
    expect(preview.getAttribute('aria-label')).toBe('Agent 过程输出');
    expect(preview.textContent).toContain('已核对三条记录 <script>');
    expect(preview.querySelector('script')).toBeNull();
    await append({eventId:'analysis-preview',sequence:7,attemptId,type:'STAGE_OUTPUT',
      payload:{stage:'ANALYZE',section:'answer-preview',index:0,text:'复核完成：三条记录。'}});
    expect(preview.getAttribute('aria-label')).toBe('分析成果预览');
    expect(preview.textContent).toContain('复核完成：三条记录。');
    expect(host.querySelector('.chat-stage-markdown')?.textContent || '').not.toContain('复核完成');
    await append(...Array.from({length:12}, (_, index) => receipt(8+index,'TOOL_STARTED',{tool:`tool_${index}`})));
    expect(log.querySelectorAll('li')).toHaveLength(8);
    expect(log.textContent).not.toContain('tool_0');
    expect(log.textContent).toContain('tool_11');
    await append(receipt(20,'TOOL_STARTED',{tool:'execute',toolCallId:'q',analysisAction:'AGGREGATE:s3',publicSql:'SELECT count(*) FROM s3'}));
    expect(log.querySelector('.live-query pre').textContent).toBe('SELECT count(*) FROM s3');
    expect(log.textContent).toContain('正在统计汇总 · 表 s3');
    expect(host.querySelector('.chat-stage-activity-latest').textContent).toContain('正在统计汇总');
    await append(receipt(21,'TOOL_STARTED',{tool:'execute',toolCallId:'q2',analysisAction:'HISTORY'}),
      receipt(22,'TOOL_COMPLETED',{tool:'execute',toolCallId:'q',rowCount:0,executionState:'SUCCEEDED'}));
    expect(log.lastElementChild.lastElementChild.textContent).toContain('统计汇总 · 表 s3已完成 · 返回 0 行');
    expect(host.querySelector('.chat-stage-activity-latest').textContent).toContain('返回 0 行');
    Object.assign(message,{content:'复核完成：三条记录。',streaming:false,status:'completed',executionTerminal:true});
    await nextTick();
    expect(host.querySelector('.analysis-live-preview')).toBeNull();
    expect(host.querySelector('.chat-analysis-live')).toBeNull();
    host.querySelector('.activity-toggle').click();
    await nextTick();
    const history = host.querySelector('.chat-analysis-live');
    expect(history.textContent).toContain('tool_0');
    expect(history.textContent).toContain('已核对三条记录');
    expect(history.textContent).not.toContain('正在核对三条记录');
    expect(history.textContent).not.toContain('旧任务输出');
    expect(host.textContent.split('复核完成：三条记录。')).toHaveLength(2);
  } finally {
    app.unmount();
  }
});

it('places OpenCode activity in planning, exploration and independent task stages', async () => {
  const attemptId = 'attempt-unified';
  const message = reactive({id:'unified', role:'assistant', streaming:true, status:'running',
    executionSnapshot:{attemptId}, steps: []});
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages:[message]})});
  const receipt = (sequence, nodeType, text, openCode = true) => ({
    eventId:`unified-${sequence}`, sequence, attemptId, type:'RUNTIME_OBSERVATION',
    payload:{metadata:{eventKind:'CODING_TRACE', nodeType, openCode,
      taskId:'task-'+sequence, workerActivity:{normalizedType:'AGENT_PUBLIC_TEXT',publicText:text}}}
  });
  try {
    app.mount(host);
    message.steps = mergeExecutionSteps([], [
      receipt(1,'INTERPRETATION','正在制定计划'),
      receipt(2,'DATA_EXPLORATION','已读取授权目录'),
      receipt(3,undefined,'已处理代码请求'),
      receipt(4,undefined,'Cline output',false)
    ],message.executionSnapshot);
    await nextTick();
    const stages = [...host.querySelectorAll('.chat-stage-result')];
    expect(stages.map(stage=>stage.querySelector('h4').textContent)).toEqual(['计划生成','数据探索','Agent执行']);
    expect(stages.map(stage=>stage.querySelector('.chat-analysis-live').textContent))
      .toEqual([expect.stringContaining('正在制定计划'),expect.stringContaining('已读取授权目录'),expect.stringContaining('已处理代码请求')]);
    expect(host.textContent).not.toContain('Cline output');
  } finally {
    app.unmount();
  }
});

it('keeps a live summary while phase events are collapsed and preserves the event history after failure', async () => {
  const attemptId = 'live-attempt';
  const message = reactive({id: 'live', role: 'assistant', taskId: 'task', status: 'running',
    streaming: true, executionSnapshot: {attemptId}, steps: []});
  const event = (sequence, type, payload, extras = {}) => ({
    eventId: `live-${sequence}`, sequence, attemptId, type, payload, ...extras
  });
  const node = (sequence, nodeType, eventState) => event(sequence, 'RUNTIME_OBSERVATION', {
    metadata: {eventKind: 'WORKFLOW_NODE', nodeType, eventState}
  });
  const planningReceipt = (sequence, normalizedType, identity) => event(sequence, 'RUNTIME_OBSERVATION', {
    metadata: {eventKind: 'CODING_TRACE', taskId: 'planner', nodeType: 'INTERPRETATION',
      workerActivity: {normalizedType, ...identity}}
  });
  const applyEvents = (...events) => {
    message.steps = mergeExecutionSteps(message.steps, events, message.executionSnapshot);
    return nextTick();
  };
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [message]})});
  try {
    app.mount(host);
    await applyEvents(node(1, 'INTERPRETATION', 'RUNNING'));
    const plan = host.querySelector('.chat-stage-result');
    expect(plan.querySelector('h4').textContent).toBe('计划生成');
    expect(plan.textContent).toContain('正在理解需求并生成解释计划');
    expect(plan.closest('details')).toBeNull();
    expect(host.textContent).not.toContain('技术详情');
    expect(host.querySelector('.task-workbench')).toBeNull();
    const planDetails = plan.querySelector('.chat-stage-activity-details');
    const planSummary = planDetails.querySelector('summary');
    expect(planDetails.open).toBe(false);
    expect(planSummary.querySelector('.workbench-spinner')).not.toBeNull();
    expect(planSummary.textContent).toContain('正在理解需求并生成解释计划');
    const nodeActivity = plan.querySelector('.chat-stage-activity');
    expect(nodeActivity.querySelector('.workbench-spinner')).not.toBeNull();
    await applyEvents(planningReceipt(2, 'MODEL_REQUEST_STARTED', {requestId: 'model-1'}),
      planningReceipt(3, 'TOOL_STARTED', {toolCallId: 'read-1'}));
    const [, modelActivity, readActivity] = plan.querySelectorAll('.chat-stage-activity');
    expect(modelActivity.querySelector('.workbench-spinner')).not.toBeNull();
    expect(readActivity.querySelector('.workbench-spinner')).not.toBeNull();
    expect(planSummary.textContent).toContain('正在读取计划所需资料');
    expect(planDetails.open).toBe(false);
    planDetails.open = true;
    await applyEvents(planningReceipt(4, 'TOOL_COMPLETED', {toolCallId: 'read-1'}),
      planningReceipt(5, 'MODEL_REQUEST_COMPLETED', {requestId: 'model-1', status: 'SUCCEEDED'}));
    expect(planDetails.open).toBe(true);
    expect(planSummary.textContent).toContain('已收到模型响应');
    expect(planSummary.querySelector('.workbench-spinner')).not.toBeNull();
    planDetails.open = false;
    for (const activity of [modelActivity, readActivity]) {
      expect(activity.querySelector('.chat-stage-activity-check')).not.toBeNull();
      expect(activity.querySelector('.workbench-spinner')).toBeNull();
    }
    await applyEvents(planningReceipt(6, 'MODEL_REQUEST_STARTED', {requestId: 'model-2'}));
    const failedModel = [...plan.querySelectorAll('.chat-stage-activity')].at(-1);
    expect(failedModel.querySelector('.workbench-spinner')).not.toBeNull();
    await applyEvents(planningReceipt(7, 'MODEL_REQUEST_COMPLETED', {requestId: 'model-2', status: 'FAILED'}),
      node(8, 'INTERPRETATION', 'COMPLETED'));
    expect(failedModel.querySelector('.workbench-spinner, .chat-stage-activity-check')).toBeNull();
    expect(nodeActivity.querySelector('.chat-stage-activity-check')).not.toBeNull();

    await applyEvents(event(9, 'STAGE_OUTPUT', {stage: 'PLAN', text: '已确认检索范围。'}),
      event(10, 'STAGE_REVIEW', {stage: 'PLAN', state: 'APPROVED'}),
      event(11, 'TOOL_CALL', {}, {toolName: 'document_search'}));
    const exploration = host.querySelectorAll('.chat-stage-result')[1];
    const operation = exploration.querySelector('.chat-stage-activity');
    expect(operation.querySelector('.workbench-spinner')).not.toBeNull();
    await applyEvents(event(12, 'TOOL_RESULT', {}, {parentEventId: 'live-11', toolName: 'document_search'}),
      event(13, 'STAGE_OUTPUT', {stage: 'EXPLORE', text: '检索结果已保存。'}),
      event(14, 'RUNTIME_FAILED', {message: '后续处理失败'}));
    Object.assign(message, finalizeExecutionUi(message, 'failed'));
    await nextTick();

    expect(exploration.querySelector('.chat-stage-activity')).toBe(operation);
    expect(operation.classList.contains('done')).toBe(true);
    expect(operation.querySelector('.chat-stage-activity-check')).not.toBeNull();
    expect(exploration.querySelector('summary').textContent).toContain('任务执行失败');
    expect(exploration.querySelector('.chat-stage-activity-details').open).toBe(false);
    expect(exploration.querySelector('.chat-stage-markdown').textContent).toContain('检索结果已保存。');
    expect(plan.textContent).toContain('已确认检索范围。');
    expect(host.querySelector('.chat-stage-results .workbench-spinner')).toBeNull();
    expect(host.querySelector('.task-workbench')).toBeNull();
  } finally {
    app.unmount();
  }
});

it('updates the folded stage timer once per second and freezes it at review or termination', async () => {
  vi.useFakeTimers();
  vi.setSystemTime(new Date('2026-12-04T12:00:00+08:00'));
  const attemptId = 'timer-attempt';
  const message = reactive({id: 'timed', role: 'assistant', taskId: 'task', status: 'running',
    streaming: true, executionSnapshot: {attemptId}, steps: []});
  let sequence = 0;
  async function append(type, payload) {
    sequence++;
    message.steps = mergeExecutionSteps(message.steps, [{
      eventId: `timer-${sequence}`, sequence, attemptId, type, payload, timestamp: Date.now(),
    }], message.executionSnapshot);
    await nextTick();
  }
  const node = (nodeType, eventState) => append('RUNTIME_OBSERVATION',
    {metadata: {eventKind: 'WORKFLOW_NODE', nodeType, eventState}});
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [message]})});
  try {
    app.mount(host);
    await node('INTERPRETATION', 'RUNNING');
    const plan = host.querySelector('.chat-stage-result');
    const timer = plan.querySelector('summary [role="timer"]');
    expect(plan.querySelector('details').open).toBe(false);
    expect(timer.textContent).toBe('0 秒');
    await vi.advanceTimersByTimeAsync(2000);
    expect(timer.textContent).toBe('2 秒');
    await node('INTERPRETATION', 'COMPLETED');
    await vi.advanceTimersByTimeAsync(1000);
    await append('STAGE_REVIEW', {stage: 'PLAN', state: 'PENDING'});
    await vi.advanceTimersByTimeAsync(61_000);
    expect(timer.textContent).toBe('3 秒');

    await append('STAGE_REVIEW', {stage: 'PLAN', state: 'APPROVED'});
    await node('DATA_ACQUISITION', 'RUNNING');
    await append('STAGE_REVIEW', {stage: 'EXPLORE', state: 'APPROVED'});
    const exploration = host.querySelectorAll('.chat-stage-result')[1];
    expect(exploration.querySelector('summary .workbench-spinner')).not.toBeNull();
    const explorationTimer = exploration.querySelector('summary [role="timer"]');
    expect(explorationTimer.textContent).toBe('0 秒');
    await vi.advanceTimersByTimeAsync(62_000);
    expect(explorationTimer.textContent).toBe('1 分 02 秒');
    await append('RUNTIME_FAILED', {message: '已停止'});
    Object.assign(message, finalizeExecutionUi(message, 'failed'));
    await vi.advanceTimersByTimeAsync(5000);
    expect(explorationTimer.textContent).toBe('1 分 02 秒');
    expect(timer.textContent).toBe('3 秒');
  } finally {
    app.unmount();
    vi.useRealTimers();
  }
});

it("copies readable document and web citations with their source details", () => {
  const page = { title: "Source title", url: "https://example.com/source", snippet: "Source excerpt" };

  expect(methods.copyDocumentPageLines.call(methods, [{ ...page, rank: 3 }])).toEqual([
    "文档 3: Source title - https://example.com/source - Source excerpt"
  ]);
  expect(methods.copyWebPageLines([page])).toEqual([
    "引用 1: Source title - https://example.com/source - Source excerpt"
  ]);
});

it.each([['EXPLORE', '数据探索'], ['ANALYZE', '数据分析']])(
  'renders %s tables and source excerpts and keeps them after a later failure', async (stage, title) => {
  const attemptId = 'query-attempt';
  const message = reactive({id: 'query', role: 'assistant', streaming: true, status: 'running',
    taskId: 'task', executionSnapshot: {attemptId}, steps: []});
  const result = (sequence, queryResult) => ({
    eventId: `query-${sequence}`, sequence, attemptId, type: 'STAGE_OUTPUT',
    payload: {stage, section: `query-${sequence}`, queryResult}
  });
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [message]})});
  try {
    app.mount(host);
    message.steps = mergeExecutionSteps([], [result(1, {title: '事务查询', columns: ['状态', '等待秒数'],
      rows: [['等待', '37'], ...Array.from({length: 11}, (_, index) => ['结果', index + 2])],
      sources: [], count: 12, truncated: false})]);
    await nextTick();
    expect(host.querySelector('.chat-stage-result h4').textContent).toBe(title);
    expect(host.querySelector('.chat-stage-query table').textContent).toContain('等待37');
    expect(host.querySelectorAll('.chat-stage-query tbody tr')).toHaveLength(10);
    expect(host.querySelector('.chat-stage-query footer')).toBeNull();
    expect(host.querySelector('.chat-stage-query').textContent).toContain('查询返回 12 条');
    expect(host.querySelector('.chat-stage-choices')).toBeNull();

    message.steps = mergeExecutionSteps(message.steps, [result(2, {title: '授权文档', columns: [], rows: [],
      count: 2, truncated: false, sources: [
        {title: '运维手册', excerpt: '\r\n  <img src=x onerror=alert(1)> 示例\n\n \t\r\n\f\u200B\n 正文第二行  \r\n'},
        {title: '仅有标题的文档', excerpt: '\n \t\f\u200B\n'},
        {title: '较长的文档', excerpt: Array.from({length: 12}, (_, index) => `正文 ${index + 1}`).join('\n')}
      ]})]);
    Object.assign(message, finalizeExecutionUi(message, 'failed'));
    await nextTick();
    expect(host.querySelector('.chat-stage-query table').textContent).toContain('等待37');
    expect(host.querySelector('.chat-stage-query-sources').textContent).toContain('运维手册');
    expect(host.querySelector('.chat-stage-query-sources').textContent).toContain('<img src=x');
    expect([...host.querySelectorAll('.chat-stage-query-sources p')].map(p => p.textContent))
      .toEqual(['<img src=x onerror=alert(1)> 示例\n正文第二行',
        Array.from({length: 8}, (_, index) => `正文 ${index + 1}`).join('\n')]);
    expect(host.querySelector('.chat-stage-query-sources').textContent).toContain('仅有标题的文档');
    expect(host.querySelector('.chat-stage-query-sources img')).toBeNull();
    expect(host.querySelector('.chat-stage-choices')).toBeNull();
  } finally {
    app.unmount();
  }
});

it('renders the delivered answer as fragments arrive before the completion choice', async () => {
  const attemptId = 'delivery-attempt';
  const message = reactive({id: 'streamed-delivery', role: 'assistant', streaming: true, status: 'running',
    taskId: 'task', executionSnapshot: {attemptId}, steps: []});
  const event = (sequence, type, payload) => ({eventId: `delivery-${sequence}`, sequence, type,
    attemptId, payload: JSON.stringify({stage: 'DELIVER', ...payload})});
  const host = document.createElement('div');
  document.body.append(host);
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [message]})});
  try {
    app.mount(host);
    message.steps = mergeExecutionSteps([], [event(1, 'STAGE_OUTPUT', {index: 0, text: '**查询结果**'})]);
    await nextTick();
    expect(host.querySelector('.chat-stage-markdown strong').textContent).toBe('查询结果');
    expect(host.querySelector('.chat-stage-choices')).toBeNull();
    message.steps = mergeExecutionSteps(message.steps, [
      event(2, 'STAGE_OUTPUT', {index: 1, text: '\n\n已找到两条记录。'}),
      event(3, 'STAGE_REVIEW', {state: 'PENDING'})
    ]);
    await nextTick();
    expect(host.querySelector('.chat-stage-markdown').textContent).toContain('已找到两条记录。');
    const confirm = host.querySelector('.chat-stage-confirmation');
    const yes = confirm.querySelector('.primary');
    expect(confirm.textContent).toContain('确认交付这份结果吗？');
    expect(yes.textContent.trim()).toBe('确认交付');
    expect(confirm.querySelector('.stop').textContent.trim()).toBe('停止任务');
    expect(confirm.querySelector('textarea')).toBeNull();
    expect(document.activeElement).toBe(yes);
  } finally {
    app.unmount();
    host.remove();
  }
});

it('streams fragments into the phase message and asks the user before continuing', async () => {
  const attemptId = 'interactive-attempt';
  const message = reactive({id: 'stage-chat', role: 'assistant', taskId: 'task', status: 'running',
    executionSnapshot: {attemptId, status: 'WAIT_STAGE_REVIEW', canonicalState: 'WAITING_APPROVAL'}, steps: []});
  const event = (sequence, type, payload) => ({eventId: `stage-${sequence}`, sequence, type,
    attemptId, payload: JSON.stringify({stage: 'PLAN', ...payload})});
  const host = document.createElement('div');
  const choices = [];
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [message],
    onStageReview: decision => choices.push(decision)})});
  try {
    app.mount(host);
    message.steps = mergeExecutionSteps([], [event(1, 'STAGE_OUTPUT', {
      section: 'interpretation', index: 0, text: '**所需资料**\n\n- 流程说明\n- 报表样例'
    })]);
    await nextTick();
    expect(host.querySelector('.chat-stage-markdown strong').textContent).toBe('所需资料');
    expect(host.querySelector('.chat-stage-markdown').textContent).toContain('报表样例');
    expect(host.querySelector('.chat-stage-choices')).toBeNull();
    message.steps = mergeExecutionSteps(message.steps, [
      event(2, 'STAGE_OUTPUT', {index: 1, text: '已生成'}),
      event(3, 'STAGE_REVIEW', {state: 'PENDING'})
    ]);
    await nextTick();
    expect(host.querySelector('.chat-stage-markdown').textContent).toContain('报表样例');
    expect(host.querySelector('.chat-stage-markdown').textContent).toContain('已生成');
    host.querySelector('.chat-stage-choices .primary').click();
    expect(choices[0]).toMatchObject({choice: 'CONTINUE', stage: {stage: 'PLAN', attemptId}});
    message.steps = mergeExecutionSteps(message.steps, [event(4, 'STAGE_REVIEW', {state: 'APPROVED'})]);
    await nextTick();
    expect(host.querySelector('.chat-stage-choices')).toBeNull();
    expect(host.querySelector('.chat-stage-choice-label').textContent).toContain('已选择继续');
  } finally {
    app.unmount();
  }
});

it('lets the user edit the current requirement within the confirmation card', async () => {
  const attemptId = 'edit-requirement-attempt';
  const question = {id: 'question', role: 'user', content: '汇总本月状态'};
  const message = reactive({id: 'assistant', role: 'assistant', taskId: 'task', status: 'running',
    executionSnapshot: {attemptId}, steps: mergeExecutionSteps([], [
      {eventId: 'output', sequence: 1, type: 'STAGE_OUTPUT', attemptId, payload: {stage: 'PLAN', index: 0, text: '已生成计划'}},
      {eventId: 'review', sequence: 2, type: 'STAGE_REVIEW', attemptId, payload: {stage: 'PLAN', state: 'PENDING'}}
    ])});
  const choices = [];
  const host = document.createElement('div');
  document.body.append(host);
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [question, message],
    onStageReview: decision => choices.push(decision)})});
  try {
    app.mount(host);
    await nextTick();
    const edit = host.querySelector('.chat-stage-choices button:not(.primary):not(.stop)');
    expect(edit.textContent.trim()).toBe('修改需求');
    edit.click();
    await nextTick();
    const first = host.querySelector('textarea');
    expect(first.value).toBe(question.content);
    expect(document.activeElement).toBe(first);
    first.dispatchEvent(new KeyboardEvent('keydown', {key: 'Escape', bubbles: true}));
    await nextTick();
    expect(choices).toHaveLength(0);
    expect(host.querySelector('textarea')).toBeNull();
    document.activeElement.click();
    await nextTick();
    const input = host.querySelector('.chat-stage-correction textarea');
    const submit = host.querySelector('.chat-stage-correction-submit');
    expect(input.value).toBe(question.content);
    expect(submit.disabled).toBe(true);
    expect(host.querySelector('.chat-stage-choices')).toBeNull();

    input.value = '汇总上月状态\n附变更列表';
    input.dispatchEvent(new Event('input', {bubbles: true}));
    await nextTick();
    expect(submit.disabled).toBe(false);
    input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', isComposing: true, bubbles: true}));
    input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', shiftKey: true, bubbles: true}));
    expect(choices).toHaveLength(0);
    input.dispatchEvent(new KeyboardEvent('keydown', {key: 'Enter', bubbles: true, cancelable: true}));
    expect(choices).toHaveLength(1);
    expect(choices[0]).toMatchObject({choice: 'REVISE', correctedQuestion: input.value});
    submit.click();
    expect(choices[1]).toMatchObject(choices[0]);
    host.querySelector('.review-edit-actions button[type="button"]').click();
    await nextTick();
    host.querySelector('.chat-stage-choices .stop').click();
    expect(choices[2]).toMatchObject({choice: 'STOP', stage: {attemptId}});
    message.stageReviewSubmitting = 'PLAN';
    await nextTick();
    expect(host.querySelector('.stop').textContent.trim()).toBe('正在停止');
    expect(host.querySelectorAll('.chat-stage-choices button:disabled')).toHaveLength(3);
  } finally {
    app.unmount();
    host.remove();
  }
});

it('shows thinking during understanding until the next stage, an answer, or a terminal state', async () => {
  const attemptId = 'understanding-attempt';
  const question = {id: 'question', role: 'user', content: '本轮问题'};
  const message = reactive({id: 'understanding', role: 'assistant', taskId: 'task', status: 'running',
    streaming: true, executionSnapshot: {attemptId}, steps: []});
  const event = (sequence, type, payload) => ({
    eventId: `understanding-${sequence}`, sequence, type, attemptId, payload
  });
  const output = event(1, 'STAGE_OUTPUT', {stage: 'UNDERSTAND', index: 0, text: question.content});
  const pending = event(2, 'STAGE_REVIEW', {stage: 'UNDERSTAND', state: 'PENDING'});
  const approved = event(3, 'STAGE_REVIEW', {stage: 'UNDERSTAND', state: 'APPROVED'});
  const generating = event(4, 'MODEL_PROGRESS', {phase: 'GENERATING'});
  const plan = event(5, 'STAGE_OUTPUT', {stage: 'PLAN', index: 0, text: '分析计划'});
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [question, message]})});
  const indicator = () => host.querySelector('.chat-stage-thinking[role="status"]');
  const showEvents = async (...events) => {
    message.steps = mergeExecutionSteps([], [output, ...events]);
    await nextTick();
  };
  try {
    app.mount(host);
    await showEvents();
    expect(indicator()?.textContent).toContain('模型正在思考');

    await showEvents(pending);
    expect(indicator()).toBeNull();
    await showEvents(pending, approved, generating);
    expect(indicator()?.querySelector('.workbench-spinner')).not.toBeNull();
    expect(host.querySelector('.chat-model-progress [role="status"]')).toBeNull();

    message.content = '开始输出答案';
    await nextTick();
    expect(indicator()).toBeNull();
    message.content = '';
    await showEvents(pending, approved, generating, plan);
    expect(indicator()).toBeNull();

    message.status = 'cancelled';
    await showEvents(pending, approved);
    expect(indicator()).toBeNull();
  } finally {
    app.unmount();
  }
});

it('replays a buffered plan gradually and shows the interpretation only in the plan card', async () => {
  vi.useFakeTimers();
  const attemptId = 'legacy-interpretation';
  const question = {id: 'question', role: 'user', content: '原来提出的问题'};
  const message = reactive({id: 'replay', role: 'assistant', taskId: 'task', status: 'running',
    executionSnapshot: {attemptId, status: 'WAIT_STAGE_REVIEW'}, steps: []});
  const event = (sequence, type, stage, payload) => ({
    eventId: `replay-${sequence}`, sequence, type, attemptId, payload: {stage, ...payload}
  });
  const interpretation = '**理解的目标**\n\n' + '逐步呈现已通过校验的内容。'.repeat(30) + '最后一条分析要求。';
  const host = document.createElement('div');
  const app = createApp({render: () => h(ChatMessageListVue, {messages: [question, message]})});
  try {
    app.mount(host);
    message.steps = mergeExecutionSteps([], [
      event(1, 'STAGE_OUTPUT', 'UNDERSTAND', {index: 0, text: interpretation}),
      event(2, 'STAGE_REVIEW', 'UNDERSTAND', {state: 'APPROVED'}),
      event(3, 'STAGE_OUTPUT', 'PLAN', {section: 'interpretation', index: 0, text: interpretation}),
      event(4, 'STAGE_REVIEW', 'PLAN', {state: 'PENDING'})
    ]);
    await nextTick();
    const [understanding, plan] = host.querySelectorAll('.chat-stage-result');
    expect(understanding.textContent).toContain(question.content);
    expect(understanding.textContent).not.toContain('理解的目标');
    expect(plan.textContent).toContain('理解的目标');
    expect(plan.textContent).not.toContain('最后一条分析要求');
    expect(plan.querySelector('.chat-stage-choices')).toBeNull();

    await vi.advanceTimersByTimeAsync(1600);
    expect(plan.textContent).toContain('最后一条分析要求');
    expect(plan.querySelector('.chat-stage-choices .primary').textContent.trim()).toBe('确认继续');
  } finally {
    app.unmount();
    vi.useRealTimers();
  }
});

it('keeps governed knowledge locators navigable in the dynamic artifact markdown path',()=>{
  const id='a'.repeat(64),html=renderArtifactMarkdownHtml(`[Plan](runtime-evidence:knowledge:${id})`);
  expect(html).toContain(`href="#knowledge-evidence-${id}"`);
  expect(html).not.toContain('href="runtime-evidence:');
});
it('shows running indicators and stops them when the task ends', async () => {
  const activities=[{id:'one', sequence:1, state:'active', title:'正在计算', timeLabel:'10:00:00'}];
  const workbench = reactive({status:'active', terminal:false, steps:[], alerts:[], timings:[],
    allActivities:activities,visibleActivities:activities});
  const component = {...ChatMessageListVue, methods:{...ChatMessageListVue.methods,
    executionWorkbench:()=>workbench}};
  const host = document.createElement('div');
  const app = createApp({render:()=>h(component,{messages:[{id:'running',role:'assistant',status:'running',taskId:'task'}]})});
  try {
    app.mount(host); await nextTick();
    expect(host.querySelectorAll('.workbench-spinner')).toHaveLength(3);
    expect(host.querySelector('[role="log"]').getAttribute('tabindex')).toBe('0');
    workbench.terminal=true;workbench.status='cancelled';await nextTick();
    expect(host.querySelectorAll('.workbench-spinner')).toHaveLength(0);
  } finally {app.unmount();}
});
it('follows new log events until the reader scrolls up, and resumes at the bottom', () => {
  const directive = ChatMessageList.directives.followActivity;
  const el = document.createElement('div');
  Object.defineProperties(el,{scrollHeight:{value:800,writable:true},clientHeight:{value:240}});
  directive.mounted(el);
  expect(el.scrollTop).toBe(800);
  el.scrollTop=100;el.dispatchEvent(new Event('scroll'));
  el.scrollHeight=900;directive.updated(el,{value:'new',oldValue:'old'});
  expect(el.scrollTop).toBe(100);
  el.scrollTop=660;el.dispatchEvent(new Event('scroll'));
  el.scrollHeight=1000;directive.updated(el,{value:'next',oldValue:'new'});
  expect(el.scrollTop).toBe(1000);
  el.scrollTop=600;directive.updated(el,{value:'next',oldValue:'next'});
  expect(el.scrollTop).toBe(600);
  directive.beforeUnmount(el);
});
it('removes the business execution rail on completion and keeps the result', async () => {
  const message = reactive({ id: 'business-delivery', role: 'assistant', taskId: 'task', status: 'running' });
  const host = document.createElement('div');
  const app = createApp({ render: () => h(ChatMessageListVue, { messages: [message], businessCanvas: true }) });
  try {
    app.mount(host);
    expect(host.querySelector('.task-workbench')).not.toBeNull();
    message.status = 'completed';
    message.streaming = true;
    message.content = '诊断结果';
    await nextTick();
    expect(host.querySelector('.task-workbench')).toBeNull();
    expect(host.querySelector('.message-delivery-content').textContent).toContain('诊断结果');
    message.status = 'failed';
    message.streaming = false;
    await nextTick();
    expect(host.querySelector('.task-workbench')).toBeNull();
  } finally {
    app.unmount();
  }
});
it('renders five numbered business steps and keeps technical recovery receipts out of the DOM', async () => {
  const event = (type, sequence, state = 'RUNNING') => ({eventId:`event-${sequence}`, sequence,
    type:'RUNTIME_OBSERVATION',status:'RUNNING',payload:{payload:{metadata:{eventKind:'CODING_TRACE',
      codingEventType:type,eventState:state,errorMessage:state==='FAILED'?'输入文件不可读':'',
      ...(type==='EXECUTION_FINISHED' ? {operationId:'calculate'} : {})}}}});
  const message = reactive({id:'business-progress-test',role:'assistant',taskId:'task',status:'running',content:'',
    steps:mergeExecutionSteps([], [event('TASK_CREATED',1),event('TASK_STARTED',2)])});
  const host=document.createElement('div');document.body.append(host);
  const app=createApp({render:()=>h(ChatMessageListVue,{messages:[message],loading:true})});
  try {
    app.mount(host);await nextTick();
    const labels=()=>[...host.querySelectorAll('.workbench-phase-strip > li')].map(row=>row.textContent.match(/\d\/\d/)[0]);
    expect(labels()).toEqual(['1/5','2/5','3/5','4/5','5/5']);
    message.steps=mergeExecutionSteps(message.steps,Array.from({length:20},(_,i)=>event('RECOVERY_RECONCILED',i+3)));
    await nextTick();expect(labels()).toEqual(['1/5','2/5','3/5','4/5','5/5']);
    expect(message.steps).toHaveLength(22);
    expect(host.textContent).not.toMatch(/Cline|Python|RECOVERY_RECONCILED|BUDGET_UPDATED/);
    message.steps=mergeExecutionSteps(message.steps,[event('EXECUTION_FINISHED',23,'FAILED'),event('BUDGET_UPDATED',24)]);
    await nextTick();
    expect(host.querySelector('.task-workbench')).toBeNull();
    expect(host.querySelector('.workbench-alerts')).toBeNull();
    const timeline=host.querySelector('.chat-stage-results');
    expect(timeline.textContent).toContain('本步未完成');
    expect(timeline.textContent).not.toMatch(/执行失败|输入文件不可读/);
    expect(timeline.querySelector('[role="alert"]')).toBeNull();
    message.status='failed';await nextTick();
    expect(timeline.textContent).toContain('执行失败');
    expect(timeline.textContent).toContain('输入文件不可读');
    expect(host.querySelector('.task-workbench')).toBeNull();
    expect(host.querySelector('.thinking-message')).toBeNull();
    expect(host.querySelector('.chat-stage-results')).toBe(timeline);
    expect(host.querySelector('[aria-label="实时执行动态"]')).toBeNull();
    expect(host.querySelector('.runtime-progress-track')).toBeNull();
  } finally {app.unmount();host.remove();}
});
it('removes the progress card when analysis finishes and keeps the report visible',async()=>{
  const message=reactive({id:'finished-report',role:'assistant',taskId:'internal-task',status:'running',content:''});
  const host=document.createElement('div');const app=createApp({render:()=>h(ChatMessageListVue,{messages:[message]})});
  try{
    app.mount(host);await nextTick();expect(host.querySelector('.task-workbench')).not.toBeNull();
    message.status='completed';message.content='分析报告正文';await nextTick();
    expect(host.querySelector('.task-workbench')).toBeNull();expect(host.textContent).toContain('分析报告正文');
  }finally{app.unmount();}
});
it('requires a persisted reference and allows exporting an archived HTML report with no text',()=>{
  const context={pdfExportAllowed:true,messageHasRenderableContent:()=>false,messageVisualReport:()=>({htmlReport:{entryFileId:'asset'}}),messageUiArtifact:()=>null};
  expect(methods.canExportMessagePdf.call(context,{role:'assistant',status:'completed'})).toBeTruthy();
  expect(methods.canExportMessagePdf.call(context,{role:'assistant',streaming:true})).toBeFalsy();
  context.messageVisualReport=()=>null;context.messageUiArtifact=()=>({artifactId:'archived-report'});
  expect(methods.canExportMessagePdf.call(context,{role:'assistant',status:'completed'})).toBeFalsy();
  context.conversationId='conversation-1';context.messageHasRenderableContent=()=>true;
  expect(methods.canExportMessagePdf.call(context,{id:'answer-1',taskId:'task-1',role:'assistant',status:'completed'})).toBeTruthy();
  context.pdfExportAllowed=false;
  expect(methods.canExportMessagePdf.call(context,{role:'assistant',status:'completed'})).toBeFalsy();
});
it('renders archived workspace code verbatim without report cleanup and keeps HTML inert',()=>{
  const source="def total(values):\n    label = 'keep : literal [evidence:literal]'\n    return sum(values)\n";
  const content=`main.py\n\`\`\`\`python\n${source}\`\`\`\`\n<script>window.injected=true</script>`;
  const html=methods.renderMarkdown.call({},content,{memoryContext:{codingTaskProtocol:'runtime_os.coding.v2',codingResultFormat:'WORKSPACE_FILES'}});
  const body=new DOMParser().parseFromString(html,'text/html').body;
  expect(body.querySelector('pre code').textContent).toBe(source);
  expect(body.querySelector('script')).toBeNull();
  expect(body.textContent).toContain('<script>window.injected=true</script>');
});
const context = Object.fromEntries(
  Object.entries(methods).map(([name, method]) => [name, method])
);

function render(source) {
  const html = methods.collapseToolEvidenceHtml.call(context, markdown.render(source));
  return new DOMParser().parseFromString(`<main>${html}</main>`, "text/html").body.firstElementChild;
}

describe("Markdown document wrappers", () => {
  const body = "### 局限性与边界条件说明\n\n当前**未绑定手册**。\n\n- 查看 `database.schema.table_name`\n";

  it.each(["markdown", "md"])("renders existing %s-wrapped answers as documents", (language) => {
    const source = `\`\`\`${language}\n${body}\`\`\``;
    for (const html of [
      methods.renderMarkdown.call(context, source, { role: "assistant" }),
      renderArtifactMarkdownHtml(source)
    ]) {
      expect(html).toContain("<h3>局限性与边界条件说明</h3>");
      expect(html).toContain("<strong>未绑定手册</strong>");
      expect(html).toContain("<ul>");
      expect(html).toContain("<code>database.schema.table_name</code>");
      expect(html).not.toContain("<pre>");
    }
  });

  it("preserves nested code and escapes HTML within a document", () => {
    const source = '````markdown\n# Report\n\n```json\n{"value":1}\n```\n\n<script>alert(1)</script>\n````';
    const html = methods.renderMarkdown.call(context, source, { role: "assistant" });
    expect(html).toContain("<h1>Report</h1>");
    expect(html).toContain('class="language-json"');
    expect(html).not.toContain("<script>");
  });

  it("keeps Markdown examples and user-supplied source as code", () => {
    const source = `\`\`\`markdown\n${body}\`\`\``;
    expect(methods.renderMarkdown.call(context, source, { role: "user" })).toContain('class="language-markdown"');
    expect(methods.renderMarkdown.call(context, `Example:\n\n${source}`, { role: "assistant" }))
      .toContain('class="language-markdown"');
  });
});

describe("tool execution evidence", () => {
  it("collapses completed execution steps by default and allows reopening them", () => {
    const collapseContext = {
      ...context,
      expandedExecutionMessageIds: new Set(),
      loading: false
    };
    const completed = {
      id: "message-completed",
      role: "assistant",
      status: "completed",
      streaming: false,
      content: "report",
      steps: [{ id: "step-1", status: "done", title: "完成分析" }]
    };

    expect(methods.executionStepsExpanded.call(collapseContext, completed)).toBe(false);
    methods.toggleExecutionSteps.call(collapseContext, completed);
    expect(methods.executionStepsExpanded.call(collapseContext, completed)).toBe(true);
    expect(methods.executionStepsExpanded.call(collapseContext, {
      ...completed,
      id: "message-running",
      status: "streaming",
      streaming: true,
      content: ""
    })).toBe(true);
    expect(methods.executionStepsExpanded.call(collapseContext, {
      ...completed,
      id: "message-failed",
      status: "failed"
    })).toBe(true);
  });

  it("projects business steps while retaining the original technical event rows", () => {
    const message = {
      role: "assistant",
      status: "failed",
      streaming: false,
      steps: [
        { id: "runtime-start", type: "RUNTIME_STARTED", title: "后端执行中", status: "done" },
        {
          id: "planner-observation",
          type: "RUNTIME_OBSERVATION",
          title: "计划校验",
          toolName: "mcp_chatchat_mcp_server_api_template_query",
          status: "done"
        },
        { id: "runtime-failed", type: "RUNTIME_FAILED", title: "运行失败", status: "error" }
      ],
      traces: []
    };

    expect(methods.runtimeToolCalls.call(context, message)).toHaveLength(0);
    const stages = methods.runtimeProcessSteps.call(context, message);
    expect(stages.map((step) => step.id)).toEqual([1,2,3,4,5].map(number => `business-step-${number}`));
    expect(stages[0]).toMatchObject({status:'error'});
    expect(JSON.stringify(stages)).not.toContain('mcp_chatchat');
    expect(message.steps).toHaveLength(3);
  });

  it("groups child events from the same tool inside the realtime event stream", () => {
    const groupContext = { ...context, loading: false };
    const message = {
      id: "message-tool-group",
      role: "assistant",
      status: "completed",
      streaming: false,
      timestamp: 1_000,
      steps: [
        { id: "repair-1", type: "RUNTIME_OBSERVATION", title: "恢复 DAG", detail: "已恢复工作流", toolName: "dag_repair", status: "repaired", timestamp: 1_100 },
        { id: "repair-2", type: "RUNTIME_OBSERVATION", title: "校验 DAG", detail: "校验通过", toolName: "dag_repair", status: "repaired", timestamp: 1_200 }
      ]
    };

    const groups = methods.runtimeEventGroups.call(groupContext, message);
    expect(groups).toHaveLength(1);
    expect(groups[0]).toEqual(expect.objectContaining({
      id: "tool:dag_repair",
      grouped: true,
      toolName: "dag_repair",
      active: false,
      statusText: "已修复"
    }));
    expect(groups[0].children).toHaveLength(2);
  });

  it("treats the authoritative parent terminal state as final despite a stale child event", () => {
    const completed = {
      id: "message-terminal",
      role: "assistant",
      status: "completed",
      streaming: false,
      content: "report",
      steps: [{
        id: "stale-runtime-step",
        type: "RUNTIME_OBSERVATION",
        title: "后端处理中",
        detail: "正在执行后台任务",
        status: "active",
        timestamp: 1_000
      }]
    };

    const visible = methods.visibleExecutionSteps.call(context, completed);
    expect(visible[0].status).toBe("done");
    const stages = methods.runtimeProcessSteps.call(context, completed);
    expect(stages).toHaveLength(5);
    expect(stages[4]).toMatchObject({status:'done'});
    expect(stages[3].status).not.toBe('active');
    expect(methods.hasUnfinishedExecutionSteps.call(context, completed)).toBe(false);
    expect(methods.isExecutionRunning.call(context, completed)).toBe(false);
    expect(methods.runtimeStatusLabel.call(context, completed)).not.toBe("Run");
  });

  it("recognizes supporting datasets as evidence attachments", () => {
    expect(methods.isSupportingDatasetVisualization({
      presentationChannel: "supporting_dataset",
      ui: { role: "evidence_attachment", defaultCollapsed: true }
    })).toBe(true);
    expect(methods.isSupportingDatasetVisualization({
      type: "table",
      ui: { defaultView: "table" }
    })).toBe(false);
  });

  it("collapses raw tabular data by default without collapsing charts", () => {
    expect(methods.isCollapsibleRawDataVisualization.call(context, {
      type: "table",
      ui: { role: "raw_data", defaultCollapsed: true }
    })).toBe(true);
    expect(methods.rawDataVisualizationToggleLabel.call(context, {
      type: "table",
      dataset: { rowCount: 84, rows: [{ id: 1 }] },
      ui: { role: "raw_data", defaultCollapsed: true }
    })).toBe("查看原始数据（84 行）");
    expect(methods.isCollapsibleRawDataVisualization.call(context, {
      type: "chart",
      ui: { defaultCollapsed: true }
    })).toBe(false);
  });

  it("hides numbered web citation markers in dynamic report answers", () => {
    const markdownHtml = renderArtifactMarkdownHtml(
      "关注行业数据 [网页7][网页8]。\n\n风险提示 [网页3]。"
    );
    const richHtml = renderArtifactHtml(
      "<p>关注行业数据 [网页7]，并观察后续变化 [网页8]。</p>"
    );

    expect(markdownHtml).toContain("关注行业数据");
    expect(richHtml).toContain("关注行业数据");
    expect(markdownHtml).not.toMatch(/\[(?:网页|網頁)\s*\d+\]/);
    expect(richHtml).not.toMatch(/\[(?:网页|網頁)\s*\d+\]/);
  });

  it("hides decoded and full-width web markers when restoring history", () => {
    const html = methods.renderMarkdown.call(
      context,
      "历史结论 &#91;网页7&#93;，补充来源 ［网页\u200B８］。",
      { role: "assistant", sources: [], traces: [] }
    );
    const contractHtml = methods.renderMarkdown.call(
      context,
      "历史结论 &#91;网页7&#93;。",
      {
        role: "assistant",
        sources: [],
        traces: [],
        uiResponse: {
          contractVersion: "ui_response_v1",
          answer: "历史结论 &#91;网页7&#93;。",
          citations: []
        }
      }
    );

    expect(html).toContain("历史结论");
    expect(html).not.toContain("网页7");
    expect(html).not.toContain("网页\u200B８");
    expect(html).not.toContain("&#91;");
    expect(contractHtml).not.toContain("网页7");
    expect(contractHtml).not.toContain("&#91;");
  });

  it("repairs uneven Markdown tables inside structured answer blocks", () => {
    const report = [
      "## 当前持仓明细",
      "返回 2 条当前持仓。",
      "| 证券代码 (ZQDM) | 证券名称 (ZQMC) | 证券数量 (ZQSL) | 证券市值 (ZXSZ) | 当日盈亏 (DRYK) | 累计实现盈亏 (LJYK) |",
      "|---|---:|---:|---:|---:|",
      "| 600693 | 东百集团 | 2600 | 24544.00 | 749.61 | 5229.59 |",
      "| 000155 | 川能动力 | 800 | 9808.00 | 0.00 | 1033.50 |"
    ].join("\n");

    const html = methods.renderMarkdown.call(context, report, {
      role: "assistant",
      sources: [],
      traces: [],
      uiResponse: {
        contractVersion: "ui_response_v1",
        answerBlocks: [{ type: "markdown", text: report }],
        citations: []
      }
    });
    const root = new DOMParser().parseFromString(`<main>${html}</main>`, "text/html").body.firstElementChild;

    expect(root.querySelectorAll("table")).toHaveLength(1);
    expect(root.querySelectorAll("thead th")).toHaveLength(6);
    expect(root.querySelectorAll("tbody tr")).toHaveLength(2);
    expect(root.querySelector(".query-result-table-toolbar")?.textContent).toContain("2 行 / 6 列");
    expect(root.textContent).not.toContain("|---|");
  });

  it("keeps tool execution evidence collapsed by default", () => {
    const element = render([
      "## 回答结论",
      "主要回答内容。",
      "## 工具执行证据",
      "- `document_search` [检索] success 证据类型: DOCUMENT duration ms: 20 summary: 找到文档"
    ].join("\n\n"));

    const details = element.querySelector("details.tool-evidence-details");
    expect(details).not.toBeNull();
    expect(details.hasAttribute("open")).toBe(false);
    expect(details.querySelector("summary")?.textContent).toContain("证据 · 工具执行证据");
    expect(details.querySelector("summary small")?.textContent).toBe("1 条");
    expect(details.querySelector(".tool-evidence-body")?.textContent).toContain("document_search");
  });

  it("keeps nested evidence headings inside and later peer sections outside", () => {
    const element = render([
      "## 工具调用证据",
      "### 调用摘要",
      "普通证据文本。",
      "## 后续建议",
      "这部分不应收起。"
    ].join("\n\n"));

    const details = element.querySelector("details.tool-evidence-details");
    expect(details.textContent).toContain("调用摘要");
    expect(details.textContent).not.toContain("后续建议");
    expect(element.querySelector(":scope > h2")?.textContent).toBe("后续建议");
  });
});

it('only offers a bound browser workbook for the terminal run',()=>{
  const target={runId:'run',taskId:'task'};
  const file={...target,id:'a'.repeat(64),sha256:'b'.repeat(64),fileName:'data.xlsx',sourceRef:'browser-export:xlsx:'+'c'.repeat(64)};
  const result={...target,terminal:true,browserExports:[file,{...file,runId:'other'},{...file,sourceRef:'browser-export:selection'}]};
  const ctx={liveResults:new Map([['m',result]]),liveResultsTarget:()=>target};
  expect(methods.browserExports.call(ctx,{id:'m'})).toEqual([file]);
});

describe('OpenCode next analysis', () => {
  const content = '已完成对比。\n\n## Next analysis\n- 哪些因素贡献最大？\n- 如何验证趋势？\n- 如何验证趋势？';
  it('shows only final questions and emits a draft selection', async () => {
    const message = reactive({id:'a',role:'assistant',status:'completed',content,streaming:true});
    const select = vi.fn();
    const app = createApp(ChatMessageListVue,{messages:[message],onSelectFollowUp:select});
    const host = document.createElement('div');
    try {
      app.mount(host);
      expect(host.querySelector('.next-analysis')).toBeNull();
      message.streaming=false;
      await nextTick();
      expect(host.querySelectorAll('.next-analysis button')).toHaveLength(2);
      expect(host.querySelector('.message-markdown').textContent.trim()).toBe('已完成对比。');
      host.querySelector('.next-analysis button').click();
      expect(select).toHaveBeenCalledWith('哪些因素贡献最大？');
      for (const status of ['failed','stopped','running']) {
        message.status=status;
        await nextTick();
        expect(host.querySelector('.next-analysis')).toBeNull();
      }
    } finally { app.unmount(); }
  });
  it('retains ordinary markdown and rejects malformed or executable suggestions', () => {
    for (const text of ['## Next analysis\n- Example', '~~~\n'+content, content+'\nmore',content+'\n- fourth', 'answer\n## Next analysis\n- /run']) {
      expect(splitNextAnalysis(text)).toEqual({body:text,questions:[]});
    }
  });
  it('preserves drafts without sending or duplicating a click', () => {
    const ctx = {question:'已有内容', $nextTick:fn=>fn(),$refs:{}};
    for(let i=0;i<2;i++) ChatAssistantView.methods.selectFollowUp.call(ctx,'如何验证趋势？');
    expect(ctx.question).toBe('已有内容\n如何验证趋势？');
  });
});
