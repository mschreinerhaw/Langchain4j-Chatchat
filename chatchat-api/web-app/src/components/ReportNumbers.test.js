// @vitest-environment jsdom
import { createApp } from 'vue';
import { expect, it } from 'vitest';
import { renderReportNarrative } from '../js/utils/reportNarrative.js';
import JsonResultPreview from './JsonResultPreview.vue';
import { parseAnalysisResult } from '../js/components/JsonResultPreview.js';

const values = (host, css) => [...host.querySelectorAll(css)].map(node => node.textContent);

it('colors explicit signs in report prose and tables without rewriting digits', () => {
  const host = document.createElement('div');
  host.innerHTML = renderReportNarrative('变动**+1,250.00%**，净额−42元，收益-3.2e-5。<img src=x>\n\n|变动|总计|\n|---|---|\n|＋4.1％|100|');
  expect(values(host, '.report-plus')).toEqual(['+1,250.00%', '＋4.1％']);
  expect(values(host, '.report-minus')).toEqual(['−42', '-3.2e-5']);
  expect(host.querySelector('img')).toBeNull();
});

it('leaves dates, identifiers, ranges, code, links, list markers and unsigned numbers alone', () => {
  const html = renderReportNarrative('- 123 2026-12-26 ID-31 10-20 1e-5 [+19](https://example.com/-2) `-4`\n\n~~~sql\nselect -1\n~~~');
  expect(html).not.toMatch(/report-(plus|minus)/);
});

it('renders JSON scalar values as text, preserving signs, unsigned numbers and keys', () => {
  const host = document.createElement('div');
  const result = parseAnalysisResult('{"-42":-27,"收益":"+1.80%","总数":90,"说明":"<b>变动-0.3</b>"}');
  const app = createApp(JsonResultPreview, { result });
  app.mount(host);
  try {
    expect(values(host, '.report-plus')).toEqual(['+1.80%']);
    expect(values(host, '.report-minus')).toEqual(['-27', '-0.3']);
    expect(host.querySelector('b')).toBeNull();
    expect(host.textContent).toContain('90');
  } finally {
    app.unmount();
  }
});
