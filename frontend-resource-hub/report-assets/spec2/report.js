(()=>{
'use strict';
const $=id=>document.getElementById(id);
const spec=JSON.parse($('report-spec').textContent);
const models=JSON.parse($('models')?.textContent||'[]');
const main=document.querySelector('main'), header=main.querySelector('header');
const el=(tag,root,text,cls)=>{
  const node=document.createElement(tag);
  if(cls)node.className=cls;
  if(text!=null)node.textContent=text;
  if(root)root.append(node);
  return node;
};
const btn=(root,label,fn)=>{const b=el('button',root,label);b.type='button';b.onclick=fn;return b};
const fmt=(v,u='')=>v==null?'—':(typeof v==='number'?v.toLocaleString('zh-CN',{maximumFractionDigits:8}):String(v))+u;
const charts=[],views=[],repairs=[],issues=[];
const bar=el('div',null,null,'instruments');
header.after(bar);
const mast=header.querySelector('.mast');
mast.firstChild.textContent=({analysis:'经营分析',briefing:'管理简报',reconciliation:'数据核对'})[spec.scene]+'   /   ANALYTICS';
btn(mast,'打印报告',()=>window.print());
function hasUnit(label,unit){
  const name=String(label).trim();
  return unit && (name.endsWith('（'+unit+'）')||name.endsWith('('+unit+')'));
}
const direction=name=>String(name).split(' · ').some(part=>
  /^(?:(?:当日|累计|已实现|未实现|浮动|持仓|净|同比|环比|最大|最小|总)?(?:盈亏|损益|利润|涨跌幅?|涨跌额|增减额?|增减幅度|增长额|增长率|差异[值额]?|差额|变动额|变化率)|pnl|profit[_ ]?loss|price[_ ]?change|growth[_ ]?rate|delta|difference|diff)(?:[（(][^()（）]*[）)])?$/i.test(part.trim()));
function paint(node,name,text,unit=''){
  const parts=direction(name)&&/^([+−-]?)([0-9]+(?:,[0-9]{3})*(?:\.[0-9]+)?)([%％]?)$/.exec(text);
  if(parts){
    const flat=!/[1-9]/.test(parts[2]),loss=/^[−-]$/.test(parts[1]);
    node.classList.add(flat?'flat':loss?'loss':'gain');
    text=(flat?'':loss?parts[1]:'+')+parts[2]+parts[3];
  }
  node.textContent=text+unit;
}
function measure(root,label,value,unit){
  const box=el('div',root,null,'measure');
  el('small',box,label);
  const line=el('div',box,null,'metric-value');
  const group=el('span',line,null,'metric-number');
  const text=fmt(value),parts=text.match(/^(.+?)\s*([（(]\s*[+−-]?[\d,.]+\s*[%％]\s*[）)])\s*$/u);
  const number=el('strong',group);
  paint(number,label,parts?parts[1]:text);
  if(number.className && /^[%％]$/.test(unit) && !hasUnit(label,unit)){
    number.textContent+=unit;
    unit='';
  }
  if(unit&&!hasUnit(label,unit))el('small',group,unit);
  if(parts)el('em',line,parts[2]);
}
function exportFile(columns,rows,filename){
  const cell=x=>{
    let s=x==null?'':String(x);
    if(typeof x==='string' && /^[\s\u0000-\u001f]*[=+\-@]/.test(s))s="'"+s;
    return '"'+s.replaceAll('"','""')+'"';
  };
  const body=[columns,...rows].map(r=>r.map(cell).join(',')).join('\r\n');
  const url=URL.createObjectURL(new Blob(['\ufeff',body],{type:'text/csv;charset=utf-8'}));
  const a=el('a');a.href=url;a.download=filename+'.csv';a.click();
  setTimeout(()=>URL.revokeObjectURL(url),2000);
}
function select(key,value,origin){
  for(const v of views){
    if(v.key!==key)continue;
    v.highlight(value);
    if(v!==origin && v.linked)v.filter(value);
  }
  for(const item of charts){
    if(item.key!==key)continue;
    item.chart.dispatchAction({type:'downplay'});
    const i=item.model.categories.findIndex(x=>String(x)===String(value));
    if(value!==null && i>=0)item.chart.dispatchAction({type:'highlight',dataIndex:i});
  }
}
const displayName=(s,k)=>Object.hasOwn(s.labels||{},k)?s.labels[k]:k;
function grid(root,s,index,fields,source,key){
  const controls=el('div',root,null,'controls');
  const count=el('span',controls);
  const search=el('input',controls);search.type='search';search.placeholder='筛选当前数据';search.setAttribute('aria-label',search.placeholder);
  let column;
  if(s.kind==='ledger'){
    column=el('select',controls);
    column.setAttribute('aria-label','筛选字段');
    el('option',column,'全部字段').value='';
    fields.forEach((k,i)=>{el('option',column,displayName(s,k)).value=String(i)});
    column.onchange=()=>{drawer.hidden=true;render()};
  }
  const units=s.units||{},total=s.totals||[],rows=source.map(r=>r.slice());
  let display=fields.slice(),sort=-1,dir=1,selection=null,linkedValue=null;
  if(s.compare?.length===2){
    const [i,j]=s.compare.map(k=>fields.indexOf(k));
    const title='差异（左减右）';display.push(title);
    for(const row of rows)row.push(typeof row[i]==='number'&&typeof row[j]==='number'?Number((row[i]-row[j]).toPrecision(14)):null);
    if(Object.hasOwn(units,fields[i]))units[title]=units[fields[i]];
  }
  const scroll=el('div',root,null,'sheet'),table=el('table',scroll);
  const head=el('thead',table),group=el('tr',head,null,'group'),labels=el('tr',head);
  const body=el('tbody',table),foot=el('tfoot',table);
  const drawer=el('div',root,null,'drawer');drawer.hidden=true;
  let rendered=[],prev;
  const headers=[];
  for(const [i,k] of display.entries()){
    let name=Object.hasOwn(s.groups||{},k)?s.groups[k]:i===0?'维度':i===display.length-1 && s.compare?.length?'核对':'指标';
    if(name!==prev){el('th',group,name);prev=name}else group.lastChild.colSpan++;
    const th=el('th',labels);
    const u=s.rowUnits && i===1?'':Object.hasOwn(units,k)?units[k]:'';
    const caption=displayName(s,k);
    const text=caption+(u&&!hasUnit(caption,u)?' ('+u+')':'');
    const b=btn(th,text,()=>{dir=sort===i?-dir:1;sort=i;render()});
    headers.push({th,b,text});
  }
  if(!s.groups && display.length<3)group.remove();
  const maxValues=display.map((_,i)=>Math.max(0,...rows.map(r=>typeof r[i]==='number'?Math.abs(r[i]):0)));
  const metric=(row,i)=>i===1 && (s.rowUnits||display.length===2) && direction(row[0])?row[0]:displayName(s,display[i]);
  const open=row=>{
    selection=row;drawer.hidden=false;drawer.replaceChildren();
    btn(drawer,'收起明细',()=>{drawer.hidden=true;select(key,null,view)});
    const dl=el('dl',drawer);
    display.forEach((k,i)=>{
      const wrap=el('div',dl);el('dt',wrap,displayName(s,k));paint(el('dd',wrap),metric(row,i),fmt(row[i]),s.rowUnits && i===1?s.rowUnits[rows.indexOf(row)]:Object.hasOwn(units,k)?units[k]:'');
    });
    if(s.ref)el('div',drawer,'计算结果 · '+s.ref+'  /  行 '+(rows.indexOf(row)+1),'origin');
    select(key,row[0],view);
  };
  function render(){
    const q=search.value.trim().toLocaleLowerCase();
    rendered=rows.filter(r=>(linkedValue===null||String(r[0])===String(linkedValue))&&(!q||r.some((x,i)=>(!column?.value||Number(column.value)===i)&&String(x??'').toLocaleLowerCase().includes(q))));
    if(sort>=0)rendered.sort((a,b)=>{
      const x=a[sort],y=b[sort];
      if(x==null||y==null)return Number(x==null)-Number(y==null);
      return dir*(typeof x==='number'&&typeof y==='number'?x-y:String(x).localeCompare(String(y),'zh-CN',{numeric:true}));
    });
    headers.forEach(({th,b,text},i)=>{b.textContent=text+(i===sort?(dir===1?' ↑':' ↓'):' ↕');th.setAttribute('aria-sort',i===sort?(dir===1?'ascending':'descending'):'none')});
    body.replaceChildren();foot.replaceChildren();
    count.textContent='数据明细  '+rendered.length+' / '+rows.length;
    for(const row of rendered){
      const tr=el('tr',body);tr.tabIndex=0;tr.onclick=()=>open(row);
      tr.onkeydown=e=>{if(e.key==='Enter')open(row)};
      tr.classList.toggle('selected',row===selection);
      row.forEach((v,i)=>{
        const td=el('td',tr);
        paint(td,metric(row,i),fmt(v),s.rowUnits && i===1?s.rowUnits[rows.indexOf(row)]:'');
        if(!s.rowUnits && typeof v==='number' && maxValues[i] && rows.length>1 && ['ranking','table','reconcile'].includes(s.kind)){
          const size=Math.abs(v)/maxValues[i]*88;
          td.style.backgroundImage='linear-gradient(to right,rgba(20,143,136,.1) '+size+'%, transparent '+size+'%)';
        }
        if(i===fields.length && v!=null && v!==0)td.classList.add('exception');
      });
    }
    if(total.length){
      const tr=el('tr',foot);
      display.forEach((k,i)=>{
        const vals=rendered.map(r=>r[i]).filter(x=>typeof x==='number');
        const value=total.includes(k)&&vals.length?fmt(Number(vals.reduce((a,b)=>a+b,0).toPrecision(14))):'';
        const cell=el('td',tr);
        paint(cell,displayName(s,k),value);
        if(!i)cell.prepend('筛选合计 ');
      });
    }
  }
  const view={key,linked:!!s.link,filter(v){linkedValue=v;drawer.hidden=true;render()},
    highlight(v){selection=v==null?null:rows.find(r=>String(r[0])===String(v));if(v===null)drawer.hidden=true;render()}};
  views.push(view);
  search.oninput=()=>{drawer.hidden=true;render()};
  btn(controls,'重置',()=>{sort=-1;search.value='';if(column)column.value='';linkedValue=null;select(key,null,view)});
  btn(controls,'导出 CSV',()=>exportFile(display.map(k=>displayName(s,k)),rendered,'section-'+index));
  render();
}
function setupChart(i,key){
  const node=$('chart-'+i),original=models[i],chart=echarts.getInstanceByDom(node);
  const financial=original.theme==='financial-light';
  const model=financial?financialChartView(original):original;
  if(!chart){issues.push('chart '+i+' unavailable');return}
  charts.push({chart,model,key});
  chart.on('click',p=>select(key,model.categories[p.dataIndex],null));
  if(model.names.length===1 && model.categories.length<=12 && !(financial && model.kind==='horizontal_bar') && ['bar','horizontal_bar','line'].includes(model.kind)){
    const labelUnit=model.options.format==='fraction'||model.options.format==='percent'?'%':model.options.unit||'';
    const factor=model.options.format==='fraction'?100:1;
    const labels=financial?model.values[0].map(financialNumber(model.options)):model.values[0].map(v=>v==null?'':fmt(Number((v*factor).toPrecision(12)),labelUnit));
    const maxLen=Math.max(...labels.map(v=>v.length));
    const show=model.kind==='horizontal_bar'?maxLen<16:maxLen*8<node.clientWidth/model.categories.length;
    if(show && model.options.labels!==false)chart.setOption({series:[{label:{show:true,position:model.kind==='horizontal_bar'?'right':'top',fontWeight:600,...(financial?{}:{formatter:p=>labels[p.dataIndex],color:getComputedStyle(document.body).getPropertyValue('--ink').trim()})},labelLayout:{hideOverlap:true}}]});
  }
  const horizontal=model.kind==='horizontal_bar';
  if(['bar','horizontal_bar','line'].includes(model.kind)){
    const dimension=horizontal?'yAxis':'xAxis';
    const width=Math.max(...model.categories.map(v=>Array.from(String(v)).reduce((n,c)=>n+(/[\x00-\xff]/.test(c)?7:13),0)));
    const patch={legend:{show:model.names.length>1},grid:{top:model.names.length>1?48:22,bottom:18,left:14,right:horizontal?106:28,containLabel:true}};
    if(financial && horizontal){
      patch.grid.right=chart.getOption().grid[0].right;
      if(chart.getOption().xAxis.length>1)patch.grid.top=72;
    }
    const room=horizontal?Math.min(200,Math.round(node.clientWidth*.38)):Math.max(36,Math.floor((node.clientWidth-90)/model.categories.length));
    if(width>room)repairs.push('chart '+(i+1)+' labels wrapped');
    patch[dimension]={axisLabel:{width:financial?Math.min(Math.max(width+4,32),room,200):Math.min(Math.max(48,room),200),overflow:'breakAll',lineHeight:15,hideOverlap:true,interval:horizontal||(model.theme==='financial-light'&&width+12<=room)?0:'auto'}};
    if(horizontal)node.style.height=Math.min(1100,Math.max(205,model.categories.length*Math.max(32,Math.ceil(width/room)*17+6)+65))+'px';
    chart.setOption(patch);chart.resize();
  }
}
// Explicit snapshot sections own the headline. Repeated projections of a
// result in charts and ledgers must not consume the remaining headline slots.
const headlineKeys=new Set();
const hasSnapshot=spec.sections.some(s=>s.kind==='kpi'&&s.rows?.length===1&&s.rows[0].some(Number.isFinite));
const cards=Object.entries(spec.metrics||{}).map(([k,v])=>[Object.hasOwn(spec.metricLabels||{},k)?spec.metricLabels[k]:k.replaceAll('_',' · '),v,'']);
spec.sections.forEach((s,i)=>{
  const root=$('s'+(i+1)),ids=s.charts,model=models[ids[0]];
  const key=s.link?'link:'+s.link:'section:'+i;
  root.classList.toggle('risk',s.kind==='risk');
  let fields=s.fields,rows=s.rows;
  if(!rows && model){
    fields=['类别',...model.names];rows=model.categories.map((v,j)=>[v,...model.values.map(a=>a[j])]);
  }
  // Estimate the cost of a half-width cell from actual labels, values and prose.
  const half=(main.clientWidth-100)/2;
  const textContext=document.createElement('canvas').getContext('2d');
  textContext.font='13px "Segoe UI","Microsoft YaHei",sans-serif';
  const width=v=>textContext.measureText(String(v??'').slice(0,128)).width;
  const columns=(fields||[]).reduce((sum,f,k)=>sum+34+Math.max(width(displayName(s,f)),
    ...(rows||[]).slice(0,24).map(row=>width(fmt(row[k])))),0);
  const narrative=root.querySelector('p')?.textContent||'';
  const dense=model && ['bar','line','area'].includes(model.kind) &&
    model.categories.slice(0,40).reduce((sum,v)=>sum+width(v)+12,0)>half;
  const spacious=columns>half || dense || narrative.length>Math.max(160,half*.55) ||
    width(root.querySelector('h2').textContent)>half-45;
  const wide=s.span==='full'||spec.layout==='single'||(s.span!=='half'&&spec.layout!=='paired'&&
    (spacious||ids.length>1||fields?.length>4||rows?.length>12||s.kind==='reconcile'||spec.scene==='reconciliation'));
  root.classList.toggle('full',wide);
  root.classList.toggle('wide',wide);
  if(s.span==='auto'||!s.span)root.dataset.auto='true';
  if(!rows?.length)return;
  if((s.kind==='returns'||(s.kind==='kpi'&&(cards.length||fields.length>5)))&&rows.length===1){
    const band=el('div',root,null,'metrics');
    fields.forEach((field,j)=>{if(rows[0][j]!=null)measure(band,displayName(s,field),rows[0][j],s.units?.[field]||'')});
  }
  if(!Object.keys(spec.metrics||{}).length && rows.length===1 && (!hasSnapshot||s.kind==='kpi')){
    fields.forEach((field,j)=>{
      const unit=s.units?.[field]||'';
      const id=JSON.stringify([s.ref||i,s.row||1,field,unit,rows[0][j]]);
      if(!Number.isFinite(rows[0][j])||headlineKeys.has(id))return;
      headlineKeys.add(id);
      const prefix=s.kind==='kpi'&&fields.length>1?'':root.querySelector('h2').lastChild.textContent+' · ';
      cards.push([prefix+displayName(s,field),rows[0][j],unit]);
    });
  }
  if(s.kind==='dashboard'){
    const band=el('div',root,null,'metrics');
    fields.slice(1).forEach((field,j)=>{
      const values=rows.map(r=>r[j+1]),unit=s.units?.[field]||'';
      measure(band,displayName(s,field)+' · '+rows.at(-1)[0],values.at(-1),unit);
      const card=band.lastChild,lo=Math.min(...values),hi=Math.max(...values);
      const svg=document.createElementNS('http://www.w3.org/2000/svg','svg');
      svg.setAttribute('viewBox','0 0 200 42');
      svg.setAttribute('role','img');
      svg.setAttribute('aria-label',displayName(s,field)+' · '+rows[0][0]+' 至 '+rows.at(-1)[0]+' · 最低 '+fmt(lo,unit)+' · 最高 '+fmt(hi,unit));
      const line=document.createElementNS(svg.namespaceURI,'polyline');
      line.setAttribute('points',values.map((v,k)=>[2+196*k/(values.length-1),hi===lo?21:39-36*(v-lo)/(hi-lo)].join(',')).join(' '));
      line.setAttribute('fill','none');line.setAttribute('stroke','#245A81');line.setAttribute('stroke-width','2');
      svg.append(line);card.append(svg);
      el('small',card,rows.at(-2)[0]+' · '+fmt(values.at(-2),unit));
    });
  }
  grid(root,s,i+1,fields,rows,key);
});
if(!cards.length){
  for(const s of spec.sections){
    if(!s.rows?.length||s.rows.length>10||s.fields.length!==2)continue;
    if(s.rows.every(r=>typeof r[0]==='string'&&typeof r[1]==='number')){
      for(const r of s.rows.slice(0,s.rows.length===6?6:4))cards.push([r[0],r[1],s.rowUnits?.[s.rows.indexOf(r)]||s.units?.[s.fields[1]]||'']);
      break;
    }
  }
}
if(!cards.length){
  for(const m of models){
    if(m.names.length!==1||!m.categories.length||m.values[0].some(x=>typeof x!=='number'))continue;
    const unit=m.options.format==='percent'||m.options.format==='fraction'?'%':m.options.unit||'';
    const factor=m.options.format==='fraction'?100:1;
    for(const i of [...new Set([0,m.categories.length-1])])cards.push([String(m.categories[i])+' · '+m.names[0],m.values[0][i]*factor,unit]);
    if(cards.length>=4)break;
  }
}
for(const s of spec.sections){
  if(!s.rows || !s.fields)continue;
  if(s.link && !s.rows.every(r=>r[0]!=null))issues.push('missing link key');
}
if(!cards.length)bar.remove();
else for(const card of cards.slice(0,cards.length===6?6:5))measure(bar,...card);
if(bar.childElementCount){
  const headline=bar.cloneNode(true);
  headline.className='metrics';
  for(const band of main.querySelectorAll('section .metrics')){
    if(band.isEqualNode(headline))band.remove();
  }
}
const sections=Array.from(main.querySelectorAll('article section'));
for(let i=0;i<sections.length;i++){
  const s=sections[i],next=sections[i+1];
  if(!s.classList.contains('full')&&s.dataset.auto&&!next?.matches('section:not(.full)'))s.classList.add('full');
  else if(!s.classList.contains('full')&&next&&!next.classList.contains('full'))i++;
}
spec.sections.forEach((s,i)=>s.charts.forEach(j=>setupChart(j,s.link?'link:'+s.link:'section:'+i)));
const status=el('div',main,'正在检查','origin');status.id='spec-quality';
// Use painted text bounds, not the source label length, when checking overlap.
// ECharts may intentionally hide some labels. Density findings remain advisory.
function inspectLabels(chart,target,warnings){
  const entries=chart.getZr()?.storage?.getDisplayList?.()||[];
  const boxes=[];
  for(const node of entries){
    if(node.type!=='tspan'||node.invisible||node.ignore||!node.style?.text||!node.getBoundingRect)continue;
    const box=node.getBoundingRect().clone();
    if(node.transform)box.applyTransform(node.transform);
    if(box.width<2||box.height<2)continue;
    if(box.x< -3||box.x+box.width>chart.getWidth()+3||box.y< -3||box.y+box.height>chart.getHeight()+3)
      warnings.add(target.id+' label clipped');
    if(boxes.some(b=>Math.min(box.x+box.width,b.x+b.width)-Math.max(box.x,b.x)>4 &&
      Math.min(box.y+box.height,b.y+b.height)-Math.max(box.y,b.y)>4))
      warnings.add(target.id+' label overlap');
    boxes.push(box);
    if(boxes.length>=180){warnings.add(target.id+' dense labels');break}
  }
}
function audit(){
  const errors=issues.slice(),warnings=new Set();
  for(const {chart,model} of charts){
    const target=chart.getDom();
    if(chart.getWidth()<30||chart.getHeight()<30||!target.querySelector('canvas'))errors.push(target.id+' render');
    if(!chart.isDisposed())inspectLabels(chart,target,warnings);
    if(['line','bar','area'].includes(model.kind)&&model.categories.length*28>chart.getWidth())
      warnings.add(target.id+' dense categories');
    if(model.categories.length!==model.values[0]?.length)errors.push(target.id+' data length');
  }
  for(const n of main.querySelectorAll('h1,h2,.measure strong,figcaption,button')){
    if(n.scrollWidth>n.clientWidth+2 && n.clientWidth>0)errors.push(n.tagName+' overflow');
  }
  for(const n of main.querySelectorAll('.measure,th button,figcaption')){
    const b=n.getBoundingClientRect();
    if(!b.width||!b.height||b.top<0||b.bottom>innerHeight||b.right>innerWidth||b.left<0)continue;
    const top=document.elementFromPoint(b.left+b.width/2,b.top+b.height/2);
    if(top&&!n.contains(top)&&!top.contains(n))warnings.add((n.closest('section')?.id||'header')+' obstructed');
  }
  const rects=sections.map(s=>s.getBoundingClientRect());
  for(let i=1;i<rects.length;i++){
    const a=rects[i-1],b=rects[i];
    if(Math.min(a.right,b.right)-Math.max(a.left,b.left)>1&&Math.min(a.bottom,b.bottom)-Math.max(a.top,b.top)>1)errors.push('overlap '+i);
    if(Math.abs(a.top-b.top)<2 && Math.abs(a.height-b.height)>320 && spec.layout==='auto' && sections[i-1].dataset.auto && sections[i].dataset.auto){
      sections[i-1].classList.add('full');sections[i].classList.add('full');repairs.push('balanced sections '+i);
    }
  }
  if(document.documentElement.scrollWidth>window.innerWidth+2)errors.push('page overflow');
  for(let i=1;i<rects.length;i++){
    const a=rects[i-1],b=rects[i];
    if(Math.abs(a.top-b.top)<2&&Math.abs(a.height-b.height)>320)warnings.add('row '+i+' whitespace');
  }
  window.reportQuality={errors,repairs:[...new Set(repairs)],warnings:[...warnings],resourceVersion:spec.resourceVersion};
  status.textContent=errors.length?'需复核 · '+errors.join(', '):'检查通过 · '+spec.sections.length+' 个章节 · 点击表格行查看明细';
}
// ResizeObserver updates the canvas after the layout pass. Check settled
// geometry on the next paint so stale canvas dimensions do not fail a report.
let scheduled=0;
function scheduleAudit(){
  cancelAnimationFrame(scheduled);
  scheduled=requestAnimationFrame(()=>{scheduled=requestAnimationFrame(audit)});
}
audit();scheduleAudit();
window.addEventListener('resize',scheduleAudit);
if(document.fonts)document.fonts.ready.then(scheduleAudit);
window.addEventListener('beforeprint',()=>charts.forEach(c=>c.chart.resize()));
})();
