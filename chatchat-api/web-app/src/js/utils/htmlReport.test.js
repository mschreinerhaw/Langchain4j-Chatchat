import embeddedTheme from '../../styles/components/embedded-report.css.txt?raw';
// @vitest-environment jsdom
import {it,expect} from 'vitest';
import {webcrypto} from 'node:crypto';
import {assembleHtmlReport} from './htmlReport';
Object.defineProperty(globalThis,'crypto',{value:webcrypto,configurable:true});
async function bundle(html,extras={}){
  const sources={'output/site/report.html':html,...extras};const files=[];
  for(const [path,text] of Object.entries(sources)){const data=new TextEncoder().encode(text);const hash=Buffer.from(await webcrypto.subtle.digest('SHA-256',data)).toString('hex');files.push({path,size:data.length,sha256:hash,content:Buffer.from(data).toString('base64')});}
  return {report:{entryPath:'output/site/report.html'},files};
}
it('embeds actual local script, stylesheet, image and fetch resources with restrictive CSP',async()=>{
 const value=await assembleHtmlReport(await bundle('<link rel="stylesheet" href="css/app.css"><script defer src="app.js"></script><img src="plot.svg">',{'output/site/css/app.css':'body{background:url(../plot.svg)}','output/site/app.js':'fetch("data.json")','output/site/data.json':'{"value":12}','output/site/plot.svg':'<svg xmlns="http://www.w3.org/2000/svg"/>'}));
 expect(value).toContain("connect-src 'none'");expect(value).toContain('data:text/javascript;base64,');expect(value).toContain('data:image/svg+xml;base64,');expect(value).toContain('window.fetch=');expect(value).not.toContain('Bearer');
});
it('rejects missing resources, external URLs, modules and corrupted bytes',async()=>{
 for(const html of ['<script src="missing.js"></script>','<img src="https://example.org/x.png">','<script type="module">import x from "x"</script>'])await expect(assembleHtmlReport(await bundle(html))).rejects.toThrow();
 const bad=await bundle('<h1>Report</h1>');bad.files[0].sha256='0'.repeat(64);await expect(assembleHtmlReport(bad)).rejects.toThrow();
});
it('renders an archived workspace-relative chart without confusing it with a sibling path',async()=>{
 const value=await assembleHtmlReport(await bundle('<h1>Market analysis</h1><img src="output/charts/index_daily_change.png">',{
  'output/charts/index_daily_change.png':'archived PNG fixture',
 }));
 const document=new DOMParser().parseFromString(value,'text/html');
 expect(document.querySelector('img').getAttribute('src')).toMatch(/^data:image\/png;base64,/);
 expect(document.body.textContent).toContain('Market analysis');
});
it('preserves text and tables when an optional chart was not delivered',async()=>{
 const value=await assembleHtmlReport(await bundle('<h1>Available findings</h1><img src="charts/absent.png"><table><tr><td>42</td></tr></table>'));
 const document=new DOMParser().parseFromString(value,'text/html');
 expect(document.querySelector('img')).toBeNull();
 expect(document.querySelector('table').textContent).toContain('42');
 expect(document.body.textContent).toContain('Available findings');
 expect(document.body.textContent).not.toContain('absent.png');
});
it('removes redirects, embedded browsing contexts and navigational links',async()=>{
 const html=await assembleHtmlReport(await bundle('<meta http-equiv="refresh" content="0;url=https://example.org"><iframe src="https://example.org"></iframe><a href="https://example.org" ping="https://example.org">Source</a>'));
 const doc=new DOMParser().parseFromString(html,'text/html');expect(doc.querySelector('iframe')).toBeNull();expect(doc.querySelector('a').hasAttribute('href')).toBe(false);expect(doc.querySelector('meta[http-equiv="refresh"]')).toBeNull();
});
it('still verifies hashes on HTTP where Web Crypto is unavailable',async()=>{
 Object.defineProperty(globalThis,'crypto',{value:{},configurable:true});
 try{const value=await bundle('<h1>HTTP report</h1>');expect(await assembleHtmlReport(value)).toContain('HTTP report');value.files[0].sha256='0'.repeat(64);await expect(assembleHtmlReport(value)).rejects.toThrow();}
 finally{Object.defineProperty(globalThis,'crypto',{value:webcrypto,configurable:true});}
});
it('renders embedded PNGs covered by the delivered HTML hash without separate files',async()=>{
 const png='data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAusB9Wl6PQAAAABJRU5ErkJggg==';
 const result=await assembleHtmlReport(await bundle(`<h1>Delivered report</h1><img src="${png}">`));
 const doc=new DOMParser().parseFromString(result,'text/html');expect(doc.querySelector('img').getAttribute('src')).toBe(png);
 expect(result).toContain("connect-src 'none'");
 const changed=await bundle(`<img src="${png}">`);changed.files[0].sha256='0'.repeat(64);await expect(assembleHtmlReport(changed)).rejects.toThrow('完整性');
});
it('rejects non-image data URLs and malformed embedded images',async()=>{
 for(const ref of ['data:text/html;base64,PHNjcmlwdD4=','data:image/png;base64,@@@@','data:image/png;base64,'])await expect(assembleHtmlReport(await bundle(`<img src="${ref}">`))).rejects.toThrow();
 await expect(assembleHtmlReport(await bundle('<script src="data:text/javascript;base64,YWxlcnQoMSk="></script>'))).rejects.toThrow();
});

it('assembles responsive and lazy images from delivered files',async()=>{
 const html='<picture><source srcset="plots/large.webp 2x"><img data-src="plots/chart.png"></picture><img srcset="plots/small.gif 1x">';
 const result=await assembleHtmlReport(await bundle(html,{
  'output/site/plots/large.webp':'webp',
  'output/site/plots/chart.png':'png',
  'output/site/plots/small.gif':'gif',
 }));
 const document=new DOMParser().parseFromString(result,'text/html');
 expect(document.querySelector('source').getAttribute('srcset')).toMatch(/^data:image\/webp;base64,.* 2x$/);
 expect(document.querySelector('picture img').getAttribute('src')).toMatch(/^data:image\/png;base64,/);
 expect(document.querySelector('body > img').getAttribute('src')).toMatch(/^data:image\/gif;base64,/);
});

it('only folds marked adjacent snapshots while a single chart is rendered',async()=>{
 const html=await assembleHtmlReport(await bundle('<div><div _echarts_instance_="one"><canvas></canvas></div></div><img alt="图（静态版）" src="a.png"><img alt="other" src="a.png">',{'output/site/a.png':'abc'}));
 const doc=new DOMParser().parseFromString(html,'text/html');
 const init=[...doc.scripts].find(s=>s.textContent.includes('data-chart-fallback'));
 const img=doc.querySelector('img');
 const canvas=doc.querySelector('canvas');
 img.getBoundingClientRect=canvas.getBoundingClientRect=()=>({width:120,height:80});
 new Function('document',init.textContent)(doc);
 doc.dispatchEvent(new Event('DOMContentLoaded'));
 expect(doc.querySelectorAll('details img')).toHaveLength(1);
 expect(doc.querySelector('details img')).toBe(img);
 canvas.remove();
 await Promise.resolve();
 expect(doc.querySelector('details')).toBeNull();
 expect(doc.images).toHaveLength(2);
});

it('colors signed static and asynchronous HTML values without changing code or data', async () => {
 const html=await assembleHtmlReport(await bundle(
  '<table><tr><td>+3.5%</td><td>−1,200元</td></tr></table><p>2026-12-28 ID-1 1e-5 10-20 33</p><code>-7</code><a>+1</a>'));
 const doc=new DOMParser().parseFromString(html,'text/html');
 const script=doc.querySelector('script[data-report-signs]');
 const original=doc.body.textContent;
 new Function('document',script.textContent)(doc);
 expect(doc.body.textContent).toBe(original);
 expect(doc.querySelectorAll('.report-plus')).toHaveLength(1);
 expect(doc.querySelector('.report-plus').textContent).toBe('+3.5%');
 expect(doc.querySelectorAll('.report-minus')).toHaveLength(1);
 expect(doc.querySelector('.report-minus').textContent).toBe('−1,200');
 const cell=doc.querySelector('td');
 cell.textContent='－0.7％ 和 ＋20';
 await Promise.resolve();
 expect(cell.querySelector('.report-minus').textContent).toBe('－0.7％');
 expect(cell.querySelector('.report-plus').textContent).toBe('＋20');
 expect(doc.querySelector('[data-report-number] [data-report-number]')).toBeNull();
});

it('keeps signed summary amounts outside the embedded header text reset', async () => {
 const html=await assembleHtmlReport(await bundle(
  '<header><p class="report-summary">截至 2026-07-31，盈亏<strong>+42,263.81</strong> 元，合计 -62,827.64 元（-30,339.77），5.25%</p></header>'));
 const doc=new DOMParser().parseFromString(html,'text/html');
 new Function('document',doc.querySelector('script[data-report-signs]').textContent)(doc);
 const style=document.createElement('style');
 style.textContent=embeddedTheme;
 document.head.append(style);
 try {
  const summary=doc.querySelector('.report-summary');
  const amounts=[...summary.querySelectorAll('[data-report-number]')];
  expect(amounts.map(n=>n.textContent)).toEqual(['+42,263.81','-62,827.64','-30,339.77']);
  const resets=[...style.sheet.cssRules].filter(rule=>rule.style?.getPropertyPriority('color')==='important');
  expect(resets.some(rule=>summary.matches(rule.selectorText))).toBe(true);
  expect(amounts.some(n=>resets.some(rule=>n.matches(rule.selectorText)))).toBe(false);
 } finally { style.remove(); }
});

it('mutes verified chart captions but leaves failures and table content alone', async () => {
 const html=await assembleHtmlReport(await bundle(
  '<main><figure><footer><output id="validation-2">正在绘制</output> · 16 个观测</footer><details id="values-2"><summary>查看原始数值</summary><table><tr><td>16</td></tr></table></details></figure></main>'));
 const doc=new DOMParser().parseFromString(html,'text/html');
 new Function('document',doc.querySelector('script[data-report-signs]').textContent)(doc);
 const output=doc.querySelector('output');
 expect(output.hasAttribute('data-binding-verified')).toBe(false);
 output.textContent='数据绑定已核对';
 await Promise.resolve();
 expect(output.hasAttribute('data-binding-verified')).toBe(true);
 expect(doc.querySelector('td').textContent).toBe('16');
 output.textContent='图表绑定异常';
 await Promise.resolve();
 expect(output.hasAttribute('data-binding-verified')).toBe(false);
});
