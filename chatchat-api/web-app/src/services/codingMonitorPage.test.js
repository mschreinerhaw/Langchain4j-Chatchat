import { readFileSync } from 'node:fs';
import { JSDOM } from 'jsdom';
import { expect, it } from 'vitest';

const resource = name => readFileSync(new URL(`../../../src/main/resources/coding-monitor/${name}`, import.meta.url), 'utf8');

it('shows the unmodified error text and per-request IDs in the Coding monitor', () => {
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
    dom.window.eval(resource('app.js') + '\nselected=window.fixture;renderModels(selected.modelReceipts);renderRepairs();');
    const section = dom.window.document.querySelector('#repairs');
    expect(section.textContent).toContain('New.Provider.Code');
    expect(section.textContent).toContain('provider-1');
    expect(section.textContent).toContain('gateway-1');
    expect(section.textContent).toContain('old-provider');
    expect(section.textContent).toContain('Original Cline log');
    expect(section.querySelector('pre').textContent).toBe(message + '\n[消息已截断]');
    expect(section.querySelector('b')).toBeNull();
  } finally {
    dom.window.close();
  }
});
