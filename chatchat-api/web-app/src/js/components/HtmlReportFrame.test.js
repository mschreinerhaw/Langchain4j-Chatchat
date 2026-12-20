// @vitest-environment jsdom
import {it,expect,vi} from 'vitest';
import {createApp,h,nextTick} from 'vue';
import HtmlReportFrame from '../../components/HtmlReportFrame.vue';
import PythonVisualReport from '../../components/PythonVisualReport.vue';
import {loadHtmlReport,loadOriginalHtmlReport} from '../utils/htmlReport';
vi.mock('../utils/htmlReport',()=>({
 loadHtmlReport:vi.fn(async()=>'<html><body>Report</body></html>'),
 loadOriginalHtmlReport:vi.fn()
}));
it('sizes the report from its own sandbox and rejects foreign or invalid height messages',async()=>{
 const host=document.createElement('div');document.body.append(host);
 const app=createApp({render:()=>h(HtmlReportFrame,{report:{entryPath:'report.html'}})});
 try{
  app.mount(host);await Promise.resolve();await nextTick();
  const frame=host.querySelector('iframe');expect(frame).not.toBeNull();
  const send=(source,height)=>window.dispatchEvent(new MessageEvent('message',{source,data:{type:'runtime-html-report-size',height}}));
  send(window,2400);await nextTick();expect(frame.style.height).toBe('480px');
  send(frame.contentWindow,2400);await nextTick();expect(frame.style.height).toBe('2400px');
  for(const invalid of [-1,Infinity,'9999',200001])send(frame.contentWindow,invalid);
  await nextTick();expect(frame.style.height).toBe('2400px');
  send(frame.contentWindow,800);await nextTick();expect(frame.style.height).toBe('800px');
  expect(host.querySelector('header').textContent).not.toContain('分析报告');
  expect(frame.getAttribute('sandbox')).toBe('allow-scripts');
 }finally{app.unmount();host.remove()}
});
it('shows the delivered fallback instead of a technical error when assembly fails',async()=>{
 loadHtmlReport.mockRejectedValueOnce(new Error('missing.js'));
 const host=document.createElement('div');document.body.append(host);
 const app=createApp({render:()=>h(HtmlReportFrame,{report:{entryPath:'report.html'}},{
  fallback:()=>h('p','Verified textual findings')
 })});
 try{
  app.mount(host);await Promise.resolve();await nextTick();
  expect(host.textContent).toContain('Verified textual findings');
  expect(host.textContent).not.toContain('missing.js');
  expect(host.querySelector('iframe')).toBeNull();
 }finally{app.unmount();host.remove();}
});
it('shows verified original HTML as inert text even when report assembly fails',async()=>{
 const original='<script>throw Error("report script")</script><p>Original text</p>';
 const report={entryPath:'report.html',entryFileId:'sealed-report'};
 loadHtmlReport.mockRejectedValueOnce(new Error('报告依赖文件缺失'));
 loadOriginalHtmlReport.mockResolvedValueOnce(original);
 const host=document.createElement('div');document.body.append(host);
 const app=createApp({render:()=>h(HtmlReportFrame,{report})});
 try {
  app.mount(host);await Promise.resolve();await nextTick();
  expect(host.textContent).toContain('归档缺少报告依赖文件');
  host.querySelector('button').click();await Promise.resolve();await nextTick();
  expect(loadOriginalHtmlReport).toHaveBeenCalledWith(report,expect.any(AbortSignal));
  expect(host.querySelector('pre').textContent).toBe(original);
  expect(host.querySelector('script,iframe')).toBeNull();
 } finally { app.unmount();host.remove(); }
});
it('uses the system palette in an embedded sandbox without removing delivered scripts', async () => {
 loadHtmlReport.mockResolvedValueOnce('<html><head><style>.hero .sub b{color:white}</style></head><body><header class="hero"><h1>Report</h1><div class="sub"><span><b>Value</b></span><span class="badge">Tag</span></div></header><script>document.title="Chart";</script></body></html>');
 const host=document.createElement('div');document.body.append(host);
 const app=createApp({render:()=>h(HtmlReportFrame,{report:{entryPath:'report.html'},embedded:true})});
 try {
  app.mount(host); await Promise.resolve(); await nextTick();
  const frame=host.querySelector('iframe');
  expect(frame.getAttribute('sandbox')).toBe('allow-scripts');
  expect(frame.getAttribute('srcdoc')).toContain('color-scheme: light');
  const preview=new DOMParser().parseFromString(frame.getAttribute('srcdoc'),'text/html');
  const sample=document.createElement('div');
  sample.append(...preview.querySelectorAll('style, header'));
  host.append(sample);
  for(const element of sample.querySelectorAll('.sub, .sub b, .badge')){
   expect(getComputedStyle(element).color).toBe('rgb(51, 78, 112)');
  }
  expect(frame.getAttribute('srcdoc')).toContain('<h1>Report</h1>');
  expect(frame.getAttribute('srcdoc')).toContain('document.title="Chart";');
 } finally { app.unmount();host.remove(); }
});

it('displays only the HTML report until it cannot load, then displays the archived Markdown',async()=>{
 const report={htmlReport:{entryPath:'report.html',entryFileId:'html'},
  markdown:'# Archived Markdown',markdownReport:{entryFileId:'md',images:{}}};
 for(const available of [true,false]){
  if(!available)loadHtmlReport.mockRejectedValueOnce(new Error('preview unavailable'));
  const host=document.createElement('div');document.body.append(host);
  const app=createApp({render:()=>h(PythonVisualReport,{report})});
  try{
   app.mount(host);await Promise.resolve();await nextTick();
   expect(!!host.querySelector('iframe')).toBe(available);
   expect(!!host.querySelector('.native-markdown-report')).toBe(!available);
  }finally{app.unmount();host.remove();}
 }
});
