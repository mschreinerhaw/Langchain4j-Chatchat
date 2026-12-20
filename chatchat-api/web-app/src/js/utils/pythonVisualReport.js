import {getStoredAuthSession} from '../../services/api';
import {workspaceHeaders} from './workspaceContext';

// Re-admit the original archived bytes under the current presentation validator, without rerunning a task.
export async function reviewArchivedVisualReport(report,signal){
  const original=report?.execution,asset=original?.codeArtifact;
  if(!/^[A-Za-z0-9_-]{1,100}$/.test(asset?.fileId||'')||!original?.taskId||!original?.resultDatasetRef)throw new Error('报告归档引用无效');
  const auth=getStoredAuthSession();const headers={...(auth?.token?{Authorization:`Bearer ${auth.token}`} : {}),...workspaceHeaders()};
  async function get(path){const response=await fetch(path,{signal,headers});if(!response.ok)throw new Error('无法读取已授权报告');const body=await response.json();if(![0,200,undefined].includes(body.code))throw new Error('报告重新校验未完成');return body.data??body;}
  const file=await get(`/api/v1/interactions/user-assets/${encodeURIComponent(asset.fileId)}`);
  if(file.taskId!==original.taskId||file.sha256!==original.codeSha256||!file.runId)throw new Error('报告代码归档不匹配');
  const reviewed=await get(`/api/v1/agent/runtime/runs/${encodeURIComponent(file.runId)}/coding/${encodeURIComponent(file.taskId)}/visual-report?resultRef=${encodeURIComponent(original.resultDatasetRef)}`);
  if(reviewed.schemaVersion!=='python_visual_report.v1'||!['taskId','operationId','codeSha256','resultSha256','resultDatasetRef'].every(key=>reviewed.execution?.[key]===original[key]))throw new Error('重新校验报告的执行身份不匹配');
  return reviewed;
}

export async function downloadMarkdownReport(id) {
  if (!/^[A-Za-z0-9_-]{1,100}$/.test(id || "")) throw new Error("报告引用无效");
  const auth = getStoredAuthSession();
  const headers = { ...(auth?.token ? { Authorization: `Bearer ${auth.token}` } : {}), ...workspaceHeaders() };
  const response = await fetch(`/api/v1/interactions/user-assets/${encodeURIComponent(id)}/markdown-zip`, { headers });
  if (!response.ok) throw new Error("报告打包失败");
  const url = URL.createObjectURL(await response.blob());
  const link = document.createElement("a");
  link.href = url;
  link.download = "report.zip";
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

export async function readReportArtifact(asset,signal){
  if(!/^[A-Za-z0-9_-]{1,100}$/.test(asset?.fileId||'') || !(asset.size>0&&asset.size<=8*1024*1024))throw new Error('图表文件引用无效');
  const auth=getStoredAuthSession();
  const response=await fetch(`/api/v1/interactions/user-assets/${encodeURIComponent(asset.fileId)}/content?preview=true`,{signal,headers:{...(auth?.token?{Authorization:`Bearer ${auth.token}`} : {}),...workspaceHeaders()}});
  if(!response.ok)throw new Error(response.status===403||response.status===404?'无权访问此图表或文件已移除':`图表读取失败（${response.status}）`);
  const bytes=await response.arrayBuffer();if(bytes.byteLength!==asset.size)throw new Error('图表文件大小与已校验产物不一致');
  return bytes;
}

// Defense in depth for historical/fixture resources. No model HTML, URLs, functions or external renderers.
export function checkedPlotlyFigure(figure){
  if(!figure || !Array.isArray(figure.data)||!figure.data.length||figure.data.length>128)throw new Error('交互图缺少有效数据');
  const forbidden=new Set(['__proto__','prototype','constructor','source','src','href','url','accesstoken','mapbox','images','bdata']);let nodes=0;
  const visit=(value,depth=0)=>{
    if(depth>=40||++nodes>300000)throw new Error('交互图超过复杂度限制');
    if(Array.isArray(value)){if(value.length>100000)throw new Error('交互图数据点过多');value.forEach(item=>visit(item,depth+1));}
    else if(value&&typeof value==='object')for(const [key,item] of Object.entries(value)){if(forbidden.has(key.toLowerCase()))throw new Error('交互图包含外部资源或不安全配置');visit(item,depth+1);}
    else if(typeof value==='string'){
      const plain=value.replace(/<\/?(?:b|i|em|strong|sup|sub|extra)>|<br\s*\/?>/gi,'');
      if(value.length>20000||plain.includes('<')||/(?:https?:|javascript:|data:|file:|\/\/)/i.test(plain))throw new Error('交互图包含不安全文本');
    }else if(value!=null&&typeof value!=='boolean'&&!(typeof value==='number'&&Number.isFinite(value)))throw new Error('交互图数值无效');
  };
  for(const trace of figure.data)if(['image','scattergeo','choropleth','scattermapbox','choroplethmapbox','scattermap','choroplethmap'].includes(trace.type))throw new Error('交互图不允许联网地图或外部图像');
  visit(figure);return JSON.parse(JSON.stringify({data:figure.data,layout:figure.layout||{},frames:figure.frames||[]}));
}

/** Bounded alternative from the same validated series, never a second calculation. */
export function plotlyDataTable(figure){
  const safe=checkedPlotlyFigure(figure),rows=[];let count=0;
  const scalar=value=>value==null||['string','number','boolean'].includes(typeof value);
  for(const [index,trace] of safe.data.entries()){
    const values=Array.isArray(trace.y)?trace.y:trace.values;
    const labels=Array.isArray(trace.x)?trace.x:trace.labels;
    if(!Array.isArray(values) || labels && (!Array.isArray(labels)||labels.length!==values.length)
        || !values.every(scalar) || labels && !labels.every(scalar))continue;
    count+=values.length;
    for(let i=0;i<values.length && rows.length<200;i++)rows.push([typeof trace.name==='string'?trace.name:`序列 ${index+1}`,labels?.[i]??i+1,values[i]]);
  }
  return rows.length?{columns:['序列','类别 / 序号','数值'],rows,truncated:count>rows.length}:null;
}

export function plotlyFrameDocument(runtimeUrl,origin){
  const url=new URL(runtimeUrl,origin);if(url.origin!==new URL(origin).origin)throw new Error('绘图组件必须来自本站');
  const escaped=url.href.replace(/&/g,'&amp;').replace(/"/g,'&quot;');
  return `<!doctype html><html><head><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src 'none'; script-src ${url.origin} 'unsafe-inline'; style-src 'unsafe-inline'; img-src data: blob:; font-src data:; connect-src 'none'; frame-src 'none'; object-src 'none'; base-uri 'none'; form-action 'none'"><style>html,body,#plot{margin:0;width:100%;height:100%;overflow:hidden}body{font-family:sans-serif}</style></head><body><div id="plot"></div><script src="${escaped}"></script><script>addEventListener('message',async event=>{if(event.source!==parent||event.data?.type!=='runtime-plotly-figure')return;try{const figure=event.data.figure;const registry=Plotly.PlotSchema.get().traces;if(figure.data.some(trace=>trace.type&&!Object.hasOwn(registry,trace.type))){parent.postMessage({type:'runtime-plotly-unsupported'},'*');return;}await (document.getElementById('plot')._fullLayout?Plotly.react:Plotly.newPlot)('plot',figure.data,{...figure.layout,autosize:true},{responsive:true,displaylogo:false,showLink:false,scrollZoom:true,modeBarButtonsToRemove:['sendDataToCloud']});if(figure.frames?.length)await Plotly.addFrames('plot',figure.frames);const plot=document.getElementById('plot');if(!plot.__runtimePointHandler){plot.__runtimePointHandler=true;plot.on('plotly_click',selection=>{const point=selection.points?.[0];if(!point)return;const scalar=value=>typeof value==='number'&&Number.isFinite(value)?value:typeof value==='string'?value.slice(0,512):null;parent.postMessage({type:'runtime-plotly-point',point:{x:scalar(point.x),y:scalar(point.y),label:scalar(point.label)}},'*')});}parent.postMessage({type:'runtime-plotly-rendered'},'*');const image=await Plotly.toImage('plot',{format:'png',width:1000,height:560});parent.postMessage({type:'runtime-plotly-snapshot',image},'*')}catch(error){document.getElementById('plot').textContent='交互图渲染失败';parent.postMessage({type:'runtime-plotly-failed'},'*')}});</script></body></html>`;
}
