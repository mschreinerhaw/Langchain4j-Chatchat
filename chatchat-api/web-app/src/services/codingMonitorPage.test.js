import { readFileSync } from 'node:fs';
import { JSDOM } from 'jsdom';
import { expect, it } from 'vitest';

const resource = name => readFileSync(new URL(`../../../src/main/resources/coding-monitor/${name}`, import.meta.url), 'utf8');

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
