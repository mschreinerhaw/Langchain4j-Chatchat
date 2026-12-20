import { readFileSync } from 'node:fs';
import { JSDOM } from 'jsdom';
import { expect, it } from 'vitest';

const resource = name => readFileSync(new URL(`../../../src/main/resources/coding-monitor/${name}`, import.meta.url), 'utf8');

it('renders a native answer as structured text without executing model-supplied HTML', async () => {
  const dom = new JSDOM(resource('index.html'), { url: 'http://localhost/monitor', runScripts: 'outside-only' });
  try {
    dom.window.eval(resource('workbench.js'));
    const shell = dom.window.createAgentWorkbench({});
    shell.detail({ engineType: 'OPENCODE' });
    const text = '## Report\n| Item | Value |\n| --- | --- |\n| A | **2** |\n\n1. Check\n\n<script>literal</script>';
    shell.events(new Map([
      [1, { sequence: 1, sessionId: 'session', nativeEventType: 'native.event', workbench: { text } }],
      [2, { sequence: 2, sessionId: 'session', nativeEventType: 'turn.completed', workbench: { text: 'Done\n\n' + text } }]
    ]));
    shell.visible(true);
    await new Promise(resolve => dom.window.setTimeout(resolve, 140));
    const answer = dom.window.document.querySelector('#wb-events .wb-answer');
    expect(dom.window.document.querySelectorAll('#wb-events .wb-answer')).toHaveLength(1);
    expect(answer.textContent).toContain('Done');
    expect(answer.querySelector('h4').textContent).toBe('Report');
    expect(answer.querySelector('th').scope).toBe('col');
    expect(answer.querySelector('td strong').textContent).toBe('2');
    expect(answer.querySelector('ol li').textContent).toBe('Check');
    expect(answer.querySelector('script')).toBeNull();
    expect(answer.textContent).toContain('<script>literal</script>');
  } finally {
    dom.window.close();
  }
});

it('folds the original errors while keeping request identifiers visible', () => {
  const dom = new JSDOM(resource('index.html'), { url: 'http://localhost/monitor', runScripts: 'outside-only' });
  try {
    dom.window.setInterval = () => 0;
    const message = 'Provider refusal.\n<b>Literal text</b>';
    dom.window.fixture = {
      modelReceipts: [
        { status: 'FAILED', providerModel: 'fixture', httpStatus: 400, requestId: 'request-1',
          providerRequestId: 'provider-1', gatewayRequestId: 'gateway-1', providerErrorCode: 'New.Provider.Code',
          providerErrorMessage: message, providerErrorMessageTruncated: true },
        { status: 'FAILED', httpStatus: 400, requestId: 'old-request', providerRequestId: 'old-provider' }
      ],
      clineModelErrors: [{ message: 'Original Cline log', sessionId: 'old-session', sequence: 9 }]
    };
    dom.window.eval(resource('app.js') + '\nselected=window.fixture;renderModels(selected.modelReceipts);renderRepairs();window.rerender=renderRepairs;');
    const section = dom.window.document.querySelector('#repairs');
    expect(section.textContent).toContain('New.Provider.Code');
    expect(section.textContent).toContain('provider-1');
    expect(section.textContent).toContain('gateway-1');
    expect(section.textContent).toContain('old-provider');
    const details = [...section.querySelectorAll('details')];
    expect(details.map(row => row.querySelector('summary').textContent)).toEqual(['错误', '错误']);
    expect(details.every(row => !row.open)).toBe(true);
    expect(details[1].querySelector('pre').textContent).toBe('Original Cline log');
    expect(details[0].querySelector('pre').textContent).toBe(message + '\n[消息已截断]');
    details[1].querySelector('summary').click();
    expect(details[1].open).toBe(true);
    dom.window.rerender();
    expect([...section.querySelectorAll('details')].map(row => row.open)).toEqual([false, true]);
    expect(section.querySelector('b')).toBeNull();
  } finally {
    dom.window.close();
  }
});

it('renders native compaction alongside ordinary model events', async () => {
  const dom = new JSDOM(resource('index.html'), { url:'http://localhost/monitor', runScripts:'outside-only' });
  try {
    dom.window.eval(resource('workbench.js'));
    const shell = dom.window.createAgentWorkbench({});
    shell.detail({engineType:'OPENCODE'});
    const start = {type:'MODEL_REQUEST_STARTED',nativeEventType:'model.request.started',executionStage:'COMPACTION'};
    shell.events(new Map([
      [1,{...start,sequence:1}],
      [2,{...start,sequence:2,type:'MODEL_REQUEST_COMPLETED',nativeEventType:'model.request.completed',
        observedStatus:'SUCCEEDED',durationMs:18000,usage:{totalTokens:900}}],
      [3,{...start,sequence:3,executionStage:'PRIMARY_ANALYSIS'}],
      [4,{sequence:4,nativeEventType:'tool.failed',tool:'write',workbench:{error:'The tool call was not executed because the output token limit (stop reason: length) was reached'}}],
      [5,{sequence:5,nativeEventType:'tool.failed',tool:'write',workbench:{error:'No space left on device'}}]
    ]));
    shell.visible(true);
    await new Promise(resolve => dom.window.setTimeout(resolve, 160));
    const events = dom.window.document.querySelector('#wb-events');
    expect(events.querySelectorAll('.wb-card')).toHaveLength(5);
    expect(events.querySelector('[data-sequence="4"] strong').textContent).toContain('未执行');
    expect(events.querySelector('[data-sequence="5"] strong').textContent).toContain('失败');
    expect(events.textContent).toContain('正在请求模型');
    for (const label of ['正在压缩上下文','上下文压缩完成','18.0 秒','900 Token']) expect(events.textContent).toContain(label);
  } finally { dom.window.close(); }
});


it('matches the archived entry digest without presenting a business verdict', async () => {
  const dom = new JSDOM(resource('index.html'), { url:'http://localhost/monitor', runScripts:'outside-only' });
  try {
    dom.window.eval(resource('workbench.js'));
    const shell=dom.window.createAgentWorkbench({});
    shell.detail({engineType:'OPENCODE',chartOutputMode:'MARKDOWN_PNG',outcome:{validationStatus:'INCONCLUSIVE'}});
    const sha256='a'.repeat(64);
    shell.events(new Map([[1,{sequence:1,nativeEventType:'tool.completed',tool:'runtime_browser_test',
      toolCallId:'delivery-browser-probe',workbench:{result:JSON.stringify({entrySha256:sha256,status:'PASSED',results:[],errors:[]})}}]]));
    shell.visible(true);
    const metrics=dom.window.document.querySelector('#wb-metrics');
    for (const [digest,label,kind] of [['b'.repeat(64),'未匹配归档版本','ARTIFACT'],[sha256,'通过','ARTIFACT'],[sha256,'通过','CODE'],[sha256,'等待归档核对','INPUT']]) {
      shell.files([{kind,fileName:'page.html',size:140,sha256:digest,id:'f'}]);
      await new Promise(resolve=>dom.window.setTimeout(resolve,160));
      expect(metrics.textContent).toContain('离线渲染'+label);
      expect(metrics.textContent).toContain('配置偏好Markdown + PNG');
      expect(metrics.textContent).toContain('归档格式'+(kind==='ARTIFACT'?'HTML':'暂无归档文件'));
      expect(metrics.textContent).not.toMatch(/业务校验|INCONCLUSIVE|未判定/);
    }
  } finally { dom.window.close(); }
});
