'use strict';

window.createAgentWorkbench = function ({request, route, toolFeedback, failureReason, notice, loadOlder, download, inputHeading, agentLabel=value=>value}) {
 const byId = id => document.getElementById('wb-' + id);
 const host = document.getElementById('workbench');
 const el = (tag, value, cls) => {
  const node = document.createElement(tag);
  if (value !== undefined && value !== null) node.textContent = agentLabel(value);
  if (cls) node.className = cls;
  return node;
 };
 const button = (label, action) => {
  const node = el('button', label);
  node.type = 'button';
  node.onclick = () => Promise.resolve().then(action).catch(error => notice(error.message));
  return node;
 };
 function appendInline(node, text) {
  const parts = text.split(/(`[^`\n]+`|\*\*[^*\n]+\*\*)/);
  parts.forEach((part, index) => {
   node.append(index % 2 === 0 ? part : part.startsWith('`')
    ? el('code', part.slice(1, -1)) : el('strong', part.slice(2, -2)));
  });
 }
 function renderAnswer(text) {
  const body = el('div', undefined, 'wb-answer');
  const lines = text.split(/\r?\n/);
  const cells = line => line.trim().replace(/^\|/, '').replace(/(?<!\\)\|$/, '')
   .split(/(?<!\\)\|/).map(cell => cell.trim().replace(/\\\|/g, '|'));
  const listItem = line => line.match(/^\s*(?:([-+*])|(\d+)[.)])\s+(.+)$/);
  let paragraph, list;
  for (let i = 0; i < lines.length; i++) {
   const line = lines[i];
   const fence = line.match(/^\s*(`{3,}|~{3,}).*$/);
   const heading = line.match(/^\s{0,3}(#{1,6})\s+(.+)$/);
   const item = listItem(line);
   const header = line.includes('|') ? cells(line) : [];
   const separator = lines[i + 1]?.includes('|') ? cells(lines[i + 1]) : [];
   if (!line.trim() || fence || heading || item || separator.length) paragraph = null;
   if (!item) list = null;
   if (!line.trim()) continue;
   if (fence) {
    const code = [];
    const close = new RegExp('^\\s*' + fence[1][0] + '{' + fence[1].length + ',}\\s*$');
    while (++i < lines.length && !close.test(lines[i])) code.push(lines[i]);
    const block = el('pre');
    block.append(el('code', code.join('\n')));
    body.append(block);
   } else if (heading) {
    const title = el('h' + Math.min(6, heading[1].length + 2));
    appendInline(title, heading[2]);
    body.append(title);
   } else if (header.length > 1 && header.length === separator.length &&
    separator.every(cell => /^:?-{3,}:?$/.test(cell))) {
    const frame = el('div', undefined, 'wb-answer-table');
    const table = el('table'), head = el('thead'), data = el('tbody');
    const appendRow = (parent, values, tag) => {
     const row = el('tr');
     header.forEach((_, column) => {
      const cell = el(tag);
      if (tag === 'th') cell.scope = 'col';
      appendInline(cell, values[column] || '');
      row.append(cell);
     });
     parent.append(row);
    };
    appendRow(head, header, 'th');
    i++;
    while (lines[i + 1]?.includes('|') && cells(lines[i + 1]).length === header.length)
     appendRow(data, cells(lines[++i]), 'td');
    table.append(head, data);
    frame.append(table);
    body.append(frame);
   } else if (item) {
    const tag = item[2] ? 'ol' : 'ul';
    if (list?.localName !== tag) {
     list = el(tag);
     if (item[2]) list.start = Number(item[2]);
     body.append(list);
    }
    const entry = el('li');
    appendInline(entry, item[3]);
    list.append(entry);
   } else {
    if (!paragraph) {
     paragraph = el('p');
     body.append(paragraph);
    } else paragraph.append('\n');
    appendInline(paragraph, line);
   }
  }
  return body;
 }
 const values = rows => Array.isArray(rows) ? rows : Object.values(rows || {});
 const orderedReceipts = rows => values(rows).toSorted((left,right)=>
  (Date.parse(left.startedAt)||0)-(Date.parse(right.startedAt)||0));
 const count = value => Number.isFinite(value) ? value.toLocaleString('zh-CN') : '未记录';
 const clock = value => value ? new Date(value).toLocaleTimeString('zh-CN') : '';
 const eventTime = row => row.nativeOccurredAt || row.occurredAt;
 const safePath = value => typeof value === 'string' && /^[\p{L}\p{N}_ .@()+-]+(?:\/[\p{L}\p{N}_ .@()+-]+)*$/u.test(value)
  && !value.split('/').some(part => part.trim().startsWith('.'));
 const modelEvent = row => ['MODEL_REQUEST_STARTED','MODEL_REQUEST_COMPLETED'].includes(row.type);
 const observable = row => modelEvent(row) || ['session.created','worker.ready','task.accepted','runtime.tool.catalog','runtime.tool.completed'].includes(row.nativeEventType) || row.workbench?.text || row.tool || row.toolCallId ||
  /^(skill\.|turn\.completed|delivery\.|s3\.delivery|native\.coding\.recovery|runtime\.phase|agent\.child\.session)/.test(row.nativeEventType || '') ||
  ['ERROR_OCCURRED','FILE_CHANGED','TASK_STARTED','TASK_FINISHED','TASK_COMPLETED','TASK_FAILED','TASK_CANCELLED'].includes(row.type);
 let detail, rows, artifacts, visible = false, timer, generation = 0, viewId = 0, objectUrl;
 let tabs, active, diff, selectedText, files, newestSnapshot, terminalCache;
 const commandCards = new Map();
 const scrollFollowing = root => byId('autoscroll').checked &&
  root.scrollHeight - root.scrollTop - root.clientHeight < 80;
 function releasePreview() {
  if (objectUrl) URL.revokeObjectURL(objectUrl);
  objectUrl = null;
 }
 let projectKey='';
 const projectBar=el('div',null,'wb-actions');
 projectBar.hidden=true;
 const search=byId('search');
 const header=search.closest('header');
 if(header){
  const group=el('div');
  header.replaceWith(group);
  group.append(header,projectBar);
 }
 async function loadProject(){
  if(detail?.outcome?.status!=='COMPLETED'||!artifacts.some(f=>f.kind==='ARTIFACT'&&/\.html?$/i.test(f.fileName)))return;
  const path=route('/project'), view=generation;
  if(projectKey===path)return;
  projectKey=path;
  const active=()=>view===generation&&projectKey===path;
  function show(index){
   if(!active()||!index.versions.length)return;
   const select=el('select');
   select.setAttribute('aria-label','工程交付版本');
   const versions=index.versions;
   for(const [i,v] of versions.entries()){
    const option=el('option','v'+(versions.length-i)+' · '+new Date(v.createdAt).toLocaleString()+
      ' · 本轮归档 '+v.count+' 项'+(v.taskId===index.current?'（当前）':''));
    option.value=v.taskId;
    option.selected=v.taskId===index.current;
    select.append(option);
   }
   const restore=button('回退到此版本',async()=>{
    const target=select.value;
    if(!active()||!confirm('将所选版本设为当前工程下载版本？任务历史、原始文件及会话将保留。'))return;
    select.disabled=restore.disabled=save.disabled=true;
    try{
     const next=await request(path,{body:{expected:index.current,target}});
     if(active()){show(next);notice('已切换工程交付版本');}
    }catch(error){if(active()){projectKey='';void loadProject();}throw error;}
   });
   const save=button('下载完整工程 ZIP',async()=>{
    if(!active())return;
    save.disabled=true;
    try{
     const response=await request(path+'.zip?expected='+encodeURIComponent(index.current),{raw:true});
     const blob=await response.blob();
     if(!active())return;
     const link=el('a'),url=URL.createObjectURL(blob);
     link.download='project-'+versions.find(v=>v.taskId===index.current).digest.slice(0,12)+'.zip';
     link.href=url;link.click();setTimeout(()=>URL.revokeObjectURL(url),30000);
    }finally{save.disabled=false;}
   });
   select.onchange=()=>{
    restore.disabled=select.value===index.current;
    restore.textContent=select.selectedIndex<versions.findIndex(v=>v.taskId===index.current)?'切换到新版':'回退到此版本';
    save.disabled=!restore.disabled;
   };
   select.onchange();
   projectBar.replaceChildren(select,...(versions.length>1?[restore]:[]),save);
   projectBar.style.cssText='display:flex;flex-wrap:wrap;padding:6px 12px;gap:8px';
   projectBar.hidden=false;
  }
  try{show(await request(path));}catch(error){
   if(active()){
    projectBar.hidden=false;
    projectBar.replaceChildren(button('重新加载工程版本',()=>{projectKey='';return loadProject();}));
   }
  }
 }
 function reset() {
  byId('guide').open=false;
  delete byId('guide').dataset.signature;
  byId('guide-title').textContent='AGENTS.md 初始化 · 等待记录';
  byId('guide-body').replaceChildren();
  projectKey='';
  projectBar.replaceChildren();
  projectBar.style.display='none';
  projectBar.hidden=true;
  generation++;
  viewId++;
  detail = null;
  rows = new Map();
  artifacts = [];
  tabs = [];
  active = null;
  diff = false;
  selectedText = null;
  files = new Map();
  newestSnapshot = null;
  terminalCache = new Map();
  commandCards.clear();
  clearTimeout(timer);
  timer = null;
  for(const id of ['events','metrics','timing','files','tabs'])byId(id).replaceChildren();
  for(const id of ['copy','diff','download','history'])byId(id).disabled=true;
  byId('pdf').hidden=true;
  byId('file-name').textContent='只读';
  byId('search').value = '';
  byId('code').replaceChildren(el('p', '选择文件以查看内容。', 'wb-empty'));
  releasePreview();
  if (document.fullscreenElement === host) document.exitFullscreen().catch(() => {});
  schedule();
 }
 function schedule() {
  if (!visible || timer) return;
  timer = setTimeout(() => {
   timer = null;
   if (visible) render();
  }, 100);
 }
 function usage(receipts, field) {
  const observed = receipts.map(item => item.usage?.[field]).filter(Number.isFinite);
  return observed.length ? observed.reduce((sum, value) => sum + value, 0) : null;
 }
 function renderCheck(events) {
  const entries=artifacts.filter(f=>['ARTIFACT','CODE'].includes(f.kind)&&/\.html$/i.test(f.fileName));
  const proofs=events.filter(e=>e.tool==='runtime_browser_test'&&e.toolCallId?.startsWith('delivery-browser-'));
  const last=proofs.at(-1);
  if(!last)return '未执行';
  try{
   const proof=JSON.parse(last.workbench?.result || last.workbench?.error);
   if(!['PASSED','FAILED'].includes(proof.status))return '无法确认';
   if(!entries.length)return '等待归档核对';
   if(!/^[a-f0-9]{64}$/.test(proof.entrySha256)||!entries.some(f=>f.sha256===proof.entrySha256))return '未匹配归档版本';
   return last.nativeEventType==='tool.completed'&&proof.status==='PASSED'&&proof.errors?.length===0?'通过':'未通过';
  }catch{return '无法确认';}
 }
 function archivedFormats() {
  const formats=new Set();
  for(const file of artifacts){
   if(file.kind!=='ARTIFACT'||!file.size||!file.sha256)continue;
   const ext=/\.([a-z0-9]{1,12})$/i.exec(file.fileName)?.[1]?.toLowerCase();
   if(ext)formats.add(ext);
  }
  const priority=['html','md','json'];
  return [...priority.filter(ext=>formats.has(ext)),...[...formats].filter(ext=>!priority.includes(ext)).sort()]
    .map(ext=>ext==='md'?'Markdown':ext.toUpperCase()).join(' · ') || '暂无归档文件';
 }
 function metrics(events) {
  const receipts = orderedReceipts(detail?.modelReceipts), last = receipts.at(-1);
  const configured = events.findLast(row => row.nativeEventType === 'context.configured')?.workbench;
  const counters = detail?.outcome?.usage?.consumed;
  const started = detail?.outcome?.startedAt && Date.parse(detail.outcome.startedAt);
  const end = detail?.outcome?.endedAt && Date.parse(detail.outcome.endedAt);
  const items = [
   ['执行引擎', detail?.engineType?'Agent':'未记录'], ['模型', last?.providerModel || last?.model || configured?.model],
   ['归档格式', archivedFormats()], ['配置偏好', ({MARKDOWN_PNG:'Markdown + PNG',HTML_PNG:'HTML + PNG',HTML_JS:'HTML + JS'})[detail?.chartOutputMode]],
   ['报告归档', detail?.formalArtifactDeliveryStatus], ['离线渲染',renderCheck(events)],
   ['已校验 PNG', count(detail?.reportValidation?.pngCount)], ['数据分析耗时', null], ['绘图耗时', null], ['报告编写耗时', null],
   ['Task ID', detail?.taskId], ['Session ID', detail?.coreSessionId || detail?.sessionId],
   ['Turn ID', detail?.observedRoundId],
   ['状态', detail?.outcome?.status], ['耗时', started ? Math.max(0, ((end || Date.now())-started)/1000).toFixed(1)+' s' : null],
   ['当前上下文', count(last?.contextTokens)], ['上下文上限', count(configured?.contextWindow)],
   ['最近请求输入', count(last?.usage?.inputTokens)], ['累计输入 Token', count(usage(receipts,'inputTokens'))],
   ['累计输出 Token', count(usage(receipts,'outputTokens'))], ['累计 Token', count(usage(receipts,'totalTokens'))],
   ['模型请求', count(counters?.modelCalls)], ['工具调用', count(counters?.toolCalls)]
  ];
  const list = items.map(([title, value]) => {
   const cell = el('div');
   cell.append(el('dt', title), el('dd', value ?? '未记录'));
   return cell;
  });
  byId('metrics').replaceChildren(...list);
 }
 function renderGuide(events) {
  const panel=byId('guide'), summary=byId('guide-title'), body=byId('guide-body');
  const timeline=events.filter(e=>e.workbench?.guideState ||
   (e.nativeEventType==='model.request.completed' && Number.isInteger(e.analysisGuideCount)));
  const latest=timeline.at(-1);
  const signature=[latest?.sessionId,latest?.sequence,timeline.length,detail?.outcome?.endedAt].join('/');
  if(panel.dataset.signature===signature)return;
  panel.dataset.signature=signature;
  const offset=body.scrollTop;
  body.replaceChildren();
  const reasons={STARTER_DISABLED:'未启用分析初始化',UNSUPPORTED_MODE:'当前模式不适用',NO_CATALOG:'缺少合规目录路径',
   INVALID_CATALOG:'数据目录校验未通过',NO_DECLARATION:'目录未提供有效指引声明',INVALID_JSON:'目录 JSON 解析失败',
   ENOENT:'文件不存在',EACCES:'访问被拒绝',EPERM:'权限不足',EROFS:'文件系统只读',ENOSPC:'空间不足',INSTALL_ERROR:'写入或回读校验失败'};
  const groups=new Map();
  for(const row of timeline){
   if(!groups.has(row.sessionId))groups.set(row.sessionId,[]);
   groups.get(row.sessionId).push(row);
  }
  let label='当前已加载事件中无记录';
  if(!groups.size)body.append(el('div','新任务可等待初始化事件。历史任务请加载更早事件，旧版本可能未记录。'));
  for(const [id,rows] of [...groups].reverse()){
   const group=el('section');
   const init=rows.filter(e=>e.workbench?.guideState), last=init.at(-1)?.workbench;
   const status={STARTED:'开始初始化',VERIFIED:'已写入并回读一致',FAILED:'初始化失败',SKIPPED:'已跳过'};
   group.append(el('strong','Session '+(id||'未记录')+' · /workspace/AGENTS.md'));
   for(const e of init){
    const {guideState,guideReason}=e.workbench;
    group.append(el('div',clock(eventTime(e))+' · '+status[guideState]+(guideReason?' · '+(reasons[guideReason]||guideReason):'')));
   }
   if(last?.guideHash)group.append(el('div','文件正文 SHA-256（去首尾空白） '+last.guideHash));
   if(last?.guideText){
    const pre=el('pre');
    pre.textContent=last.guideText;
    group.append(pre);
   }
   const requests=rows.filter(e=>Number.isInteger(e.analysisGuideCount));
   let matched=0, absent=0, duplicate=0, mismatch=0, unknown=0;
   const list=el('div');
   for(const r of requests){
    let state;
    if(!r.analysisGuideCount){absent++;state='未检出';}
    else if(r.analysisGuideCount>1){duplicate++;state='重复加载';}
    else if(!last?.guideHash||!r.analysisGuideSha256){unknown++;state='已检出，缺少比对依据';}
    else if(last.guideHash!==r.analysisGuideSha256){mismatch++;state='哈希不一致';}
    else{matched++;state='正文一致';}
    list.append(el('div',clock(eventTime(r))+' · '+state+' · '+r.analysisGuideCount+' 份 / '+(r.analysisGuideChars??'—')+
     ' 字符 · analysis-core 标记 '+(r.analysisCoreCount??'—')+' · 分析命令标记 '+(r.analysisCommandCount??'—')+
     ' · 请求 '+(r.requestId||'—')+(r.analysisGuideSha256?' · SHA-256 '+r.analysisGuideSha256:'')));
   }
   const result=(status[last?.guideState]||'初始化未记录')+' · '+(requests.length?
    '请求正文一致 '+matched+'/'+requests.length+(absent?' · 未检出 '+absent:'')+(duplicate?' · 重复 '+duplicate:'')+
     (mismatch?' · 不一致 '+mismatch:'')+(unknown?' · 无法比对 '+unknown:''):'暂无请求核验记录');
   if(id===latest.sessionId)label=result;
   group.append(el('strong',result),list);
   body.append(group);
  }
  summary.textContent='AGENTS.md 初始化 · '+label+(groups.size>1?' · 共 '+groups.size+' 个会话':'');
  body.scrollTop=offset;
 }
 function timings(events) {
  const out=detail?.outcome;
  const session=detail?.sessionId;
  const current=events.filter(row=>!session||row.sessionId===session);
  const receipts=orderedReceipts(detail?.modelReceipts).filter(row=>!session||!row.nativeSessionId||row.nativeSessionId===session);
  const recorded=(type,phase)=>eventTime(current.find(row=>row.nativeEventType===type&&(!phase||row.phase===phase))||{});
  const points=[
   ['任务接收',out?.createdAt],['调度启动',out?.startedAt],
   ['开始分配',recorded('runtime.phase','ALLOCATION_STARTED')],
   ['容器已分配',recorded('runtime.phase','CONTAINER_ALLOCATED')],
   ['工作空间就绪',recorded('runtime.phase','WORKSPACE_READY')],
   ['容器启动完成',recorded('runtime.phase','CONTAINER_STARTED')],
   ['Worker API 就绪',recorded('runtime.phase','WORKER_API_READY')],
   ['Core 就绪',recorded('core.ready')],['Session 就绪',recorded('runtime.phase','SESSION_READY')],
   ['首个模型请求',receipts.find(row=>row.startedAt)?.startedAt],
   ['最后模型响应',receipts.findLast(row=>row.finishedAt)?.finishedAt],
   ['原生回合完成',recorded('turn.completed')],['Worker 停止确认',recorded('runtime.phase','WORKER_STOP_CONFIRMED')],
   ['任务完成持久化',out?.endedAt]
  ];
  const baseline=Date.parse(out?.createdAt);
  const cells=points.map(([label,time])=>{
   const point=Date.parse(time);
   const elapsed=Number.isFinite(point)&&Number.isFinite(baseline)&&point>=baseline?
    '+'+((point-baseline)/1000).toFixed(3)+' s':'未记录';
   const cell=el('div');
   cell.append(el('dt',label),el('dd',elapsed));
   if(time)cell.title=time;
   return cell;
  });
  byId('timing').replaceChildren(...cells);
 }
 function conversation(events, commands) {
  const root = byId('events'), follow = scrollFollowing(root);
  const scroll = root.scrollTop, oldHeight = root.scrollHeight, first = root.querySelector('[data-sequence]')?.dataset.sequence;
  const items = [], ordered = [];
  if (detail?.userTask || detail?.name) {
   const prompt = el('article', undefined, 'wb-message wb-user');
   const input = detail.userTask || detail.name;
   prompt.append(el('strong', '用户'), inputHeading ? inputHeading(root, detail.taskId, input, input, 'p') : el('p', input));
   items.push(prompt);
  }
  const toolKey = row => (row.workbench?.nativeSessionId || row.sessionId) + ':' + row.toolCallId;
  const starts = new Map(events.filter(row => row.nativeEventType === 'tool.started' && row.toolCallId)
   .map(row => [toolKey(row),row]));
  const modelInputs = new Map();
  for (const receipt of orderedReceipts(detail?.modelReceipts))
   for (const input of values(receipt.requestContext?.toolResults)) {
    const key = receipt.nativeSessionId + ':' + input.callId;
    if(!modelInputs.has(key))modelInputs.set(key,{input,requestId:receipt.requestId});
   }
  const exhibit = [];
  const textSlots = new Map();
  for (const row of events.filter(observable)) {
   const part = row.workbench?.textPart;
   if (!part) { exhibit.push(row); continue; }
   const slot = textSlots.get(part);
   if (slot === undefined) {
    textSlots.set(part, exhibit.length);
    exhibit.push(row);
   } else if (exhibit[slot].workbench.textPreview || !row.workbench.textPreview) {
    exhibit[slot] = row;
   }
  }
  const patchFiles = [];
  const pendingAnswers = new Map(), includedInFinal = new Set();
  for (const row of exhibit) {
   const text = row.workbench?.text;
   const session = row.workbench?.nativeSessionId || row.sessionId;
   if (!session) continue;
   if (row.nativeEventType === 'native.event' && text) {
    const pending = pendingAnswers.get(session) || [];
    pending.push(row);
    pendingAnswers.set(session, pending);
   } else if (row.nativeEventType === 'turn.completed') {
    for (const part of pendingAnswers.get(session) || []) {
     if (text?.includes(part.workbench.text)) includedInFinal.add(part);
    }
    pendingAnswers.delete(session);
   }
  }
  for (const row of exhibit) {
   if (includedInFinal.has(row)) continue;
   const view = row.workbench || {};
   const label = row.nativeEventType, when = clock(eventTime(row));
   const repeatedAnswer = label==='turn.completed' && exhibit.some(previous =>
    !includedInFinal.has(previous) && previous.sequence<row.sequence && previous.workbench?.text===view.text);
   let card;
   if (modelEvent(row)) {
    card = el('article', undefined, 'wb-card');
    const started = row.type === 'MODEL_REQUEST_STARTED';
    const title = row.executionStage === 'COMPACTION'
      ? (started ? '正在压缩上下文' : row.observedStatus === 'SUCCEEDED' ? '上下文压缩完成' : '上下文压缩未完成')
      : (started ? '正在请求模型' : row.observedStatus === 'SUCCEEDED' ? '模型响应已返回' : '模型请求未完成');
    card.append(el('strong', title));
    const metrics = [row.providerModel || row.model,
     typeof row.durationMs === 'number' ? (row.durationMs / 1000).toFixed(1) + ' 秒' : '',
     Number.isFinite(row.usage?.totalTokens) ? row.usage.totalTokens.toLocaleString() + ' Token' : ''];
    card.append(el('p', metrics.filter(Boolean).join(' · '), 'wb-muted'));
   } else if (view.text && (label === 'native.event' || label === 'turn.completed' && !repeatedAnswer)) {
    card = el('article', undefined, 'wb-message');
    const engine='Agent';
    card.append(el('strong', label==='turn.completed'?engine+' · 原生回合完成':engine), renderAnswer(view.text));
   } else if (label === 'agent.child.session' && view.nativeSessionId) {
    card = el('article', undefined, 'wb-card');
    const state = {created:'已创建',running:'执行中',completed:'已完成',failed:'失败',cancelled:'已取消'}[view.state];
    card.append(el('strong', '子会话 · ' + state), el('p', view.nativeSessionId, 'wb-muted'));
    if (view.parentSessionId) card.append(el('p', '父会话 ' + view.parentSessionId, 'wb-muted'));
   } else {
    const browser = (row.tool || row.summary)==='runtime_browser_test';
    const toolTitle = browser ? (row.toolCallId?.startsWith('delivery-browser-')?'交付前离线渲染':'浏览器验收') : row.tool || (row.toolCallId ? '工具' : undefined);
    const title = ({'task.failed':'Agent 执行失败','session.created':'Agent 会话已创建','worker.ready':'执行环境已就绪','task.accepted':'任务已接收',
      'runtime.tool.catalog':'工具目录已加载','runtime.tool.completed':'运行时工具已返回'})[label] ||
     (label === 'turn.completed' ? '原生回合完成' :
     label?.startsWith('skill.') ? 'Skill · ' + (row.name || row.skillId || label) :
     toolTitle ? toolTitle + ' · ' + ({'tool.started':'调用','tool.completed':'回执','tool.failed':'失败'}[label] || label) :
     ({TASK_STARTED:'任务开始',TASK_FINISHED:'任务结束',TASK_COMPLETED:'任务完成',TASK_FAILED:'任务失败',
       TASK_CANCELLED:'任务取消',ERROR_OCCURRED:'执行异常',FILE_CHANGED:'文件变更'}[row.type] || row.summary || label));
    card = el('article', undefined, 'wb-card');
    card.append(el('strong', title || '运行事件'));
    const call = starts.get(toolKey(row));
    const details = {...(call?.workbench || {}), ...view};
    const truncatedWrite = label==='tool.failed' && row.tool==='write' &&
     /^The tool call was not executed because the output token limit/i.test(String(details.error || '').trim());
    if (truncatedWrite) {
     card.firstChild.textContent = toolTitle + ' · 输出截断，未执行';
     card.append(el('p','模型在生成参数时达到单次输出上限，本次没有写入文件。','error'));
     const evidence=el('details');
     evidence.append(el('summary','查看原始错误'),el('pre',details.error));
     card.append(evidence);
     delete details.error;
    }
    if(browser){
     let receipt;
     try{receipt=JSON.parse(view.result || view.error);}catch{}
     const viewport=receipt?.viewport || details.viewport || 'desktop';
     const screen=({desktop:'桌面',phone:'手机',tablet:'平板'})[viewport] || '自定义';
     if(Array.isArray(receipt?.results)&&Array.isArray(receipt.errors)){
      const ok=label==='tool.completed' && receipt.status==='PASSED' && !receipt.errors.length;
      card.append(el('p',screen+' · '+(ok?'通过':receipt.status==='UNAVAILABLE'?'无法确认':'未通过')+(receipt.results.length?' · 已执行 '+receipt.results.length+' 步':''),ok?'wb-muted':'error'));
      if(receipt.projectSha256)card.append(el('small','工程版本 '+String(receipt.projectSha256).slice(0,12),'wb-muted'));
      const list=el('details');
      list.append(el('summary','操作与实际结果'));
      for(const step of receipt.results.slice(0,20))list.append(el('p',[step?.action,step?.selector,step?.actual].join(' · '),'wb-muted'));
      card.append(list);
      for(const error of receipt.errors.slice(0,10))card.append(el('pre',String(error),'error'));
      const shot=artifacts.find(file=>receipt.sha256&&file.sha256===receipt.sha256&&/\.png$/i.test(file.fileName));
      if(shot && files.get(shot.fileName)?.versions.at(-1)?.id===shot.id)
       card.append(button('查看本次截图',()=>openFile(shot.fileName)));
      delete details.result;
      delete details.error;
     }else if(label==='tool.started')card.append(el('p',screen+' · 离线 Chromium','wb-muted'));
    }
    if (label==='tool.failed' && row.tool==='runtime_python_execute' && details.error?.includes('Python source file was not found'))
     card.append(el('p','未找到 Python 脚本，本次未启动解释器。请核对脚本创建记录和工作区相对路径。','error'));
    if(label==='tool.completed'||label==='tool.failed')toolFeedback?.(card,call,row);
    if (row.toolCallId) card.append(el('p','Tool Call ID · '+row.toolCallId,'wb-muted'));
    if (row.resultBytes!=null) card.append(el('small','Core 工具输出 '+count(row.resultBytes)+' B','wb-muted'));
    const sent=modelInputs.get(row.sessionId+':'+row.toolCallId);
    if (sent) {
     card.append(el('small','下一轮已观测回执 '+count(sent.input.bytes)+' B · '+sent.requestId,'wb-muted'));
     if (row.resultSha256 && sent.input.sha256)
      card.append(el('small','Core 输出 SHA-256 '+row.resultSha256+'\n实发回执 SHA-256 '+sent.input.sha256,'wb-muted'));
    }
    if (details.paths?.length) {
     const pathList = el('ul');
     for(const path of details.paths.filter(safePath)) {
      const item = el('li');
      item.append(files.has(path) ? button(path, () => openFile(path)) : el('span',path));
      pathList.append(item);
     }
     card.append(pathList);
    }
    for (const key of ['action','mode','command','pattern','regex','query','reason','error','result'])
     if (details[key])
      card.append(el('pre',details[key]));
    if (label === 'tool.failed') {
     const processStatus = [
      Number.isInteger(view.exitCode) ? '退出码 ' + view.exitCode : '',
      view.signal ? '终止信号 ' + view.signal : '',
     ].filter(Boolean).join(' ? ');
     if (processStatus) card.append(el('small', processStatus, 'wb-muted'));
     if (view.stderr) card.append(el('small', '错误输出', 'wb-muted'), el('pre', view.stderr, 'wb-muted'));
    }
    const patch = details.patch || details.diff;
    if (patch && label !== 'tool.started') card.append(button('查看工具补丁', () => showPatch(patch)));
    if (patch && label === 'tool.completed') {
     for (const path of details.paths || []) if (safePath(path)) patchFiles.push({path,patch,sequence:row.sequence});
    }
   }
   if(!view.error){
    const reason=failureReason?.(row);
    if(reason)card.append(el('p',reason,'failure-reason'));
   }
   card.dataset.sequence = row.sequence;
   card.append(el('small', [when, '#'+row.sequence].filter(Boolean).join(' · '), 'wb-muted'));
   ordered.push({card,at:Date.parse(eventTime(row))});
  }
  const pending=commands.slice();
  for(const event of ordered){
   while(pending.length&&pending[0].at<=event.at)items.push(pending.shift().card);
   items.push(event.card);
  }
  items.push(...pending.map(command=>command.card));
  if (!exhibit.length&&!commands.length) items.push(el('p', '尚无已记录的 Agent 操作。', 'wb-empty'));
  root.replaceChildren(...items);
  for(const command of commands)command.start();
  const newFirst = root.querySelector('[data-sequence]')?.dataset.sequence;
  if (first && newFirst && Number(newFirst) < Number(first)) root.scrollTop = scroll + root.scrollHeight - oldHeight;
  else root.scrollTop = follow ? root.scrollHeight : scroll;
  byId('history').disabled = events.length===0 || events[0].sequence<=1;
  return patchFiles;
 }
 function mergeFile(path, file, revision) {
  if (!safePath(path)) return;
  if (!files.has(path)) files.set(path,{path,versions:[]});
  const entry = files.get(path);
  if (file?.id) {
   const known = entry.versions.findIndex(item => (file.sha256 && item.sha256 === file.sha256) || item.id === file.id);
   entry.versions.push(known < 0 ? file : entry.versions.splice(known,1)[0]);
  }
  if (revision) Object.assign(entry, revision);
 }
 function inventory(events) {
  files = new Map();
  for (const file of artifacts.toSorted((left,right) => left.createdAt-right.createdAt)) {
   if (file.kind === 'LOG') continue;
   mergeFile(file.fileName, file);
  }
  let last;
  for (const execution of values(detail?.executions).toSorted((left,right) => Date.parse(left.finishedAt || 0)-Date.parse(right.finishedAt || 0))) {
   for (const source of execution.sourceSnapshots || []) {
    if (!source.assetId || !safePath(source.path)) continue;
    mergeFile(source.path, {id:source.assetId,fileName:source.path.split('/').at(-1),sha256:source.sha256},{observed:true});
    last = {path:source.path, id:source.assetId};
   }
  }
  for (const row of events) {
   for (const path of row.workbench?.paths || []) mergeFile(path, null);
  }
  if (last && newestSnapshot !== last.id) {
   newestSnapshot = last.id;
   if (!active || active===last.path && !diff) openFile(last.path);
  }
 }
 function tree() {
  const filter = byId('search').value.trim().toLowerCase(), root = byId('files');
  const closed = new Set([...root.querySelectorAll('details:not([open])')].map(node => node.dataset.path));
  const entries = [...files.values()].filter(file => file.path.toLowerCase().includes(filter))
   .sort((left,right) => left.path.localeCompare(right.path));
  const fragment = document.createDocumentFragment(), folders = new Map();
  for (const file of entries) {
   const parts = file.path.split('/'), name = parts.pop();
   let parent = fragment, prefix = '';
   for (const part of parts) {
    prefix += part+'/';
    if (!folders.has(prefix)) {
     const folder = el('details');
     folder.dataset.path = prefix;
     folder.open = filter || !closed.has(prefix);
     folder.append(el('summary',part));
     parent.append(folder);
     folders.set(prefix,folder);
    }
    parent = folders.get(prefix);
   }
   const status = file.versions.length>1?'已修改':file.versions.length||file.patch?'已记录':'仅操作记录';
   const leaf = button(name,() => openFile(file.path));
   leaf.className = 'wb-leaf';
   leaf.title = file.path;
   leaf.setAttribute('aria-current',String(active===file.path));
   leaf.append(el('small',status));
   parent.append(leaf);
  }
  root.replaceChildren(fragment);
  if (!entries.length) root.append(el('p', filter ? '无匹配文件。' : '尚无已授权文件。','wb-empty'));
 }
 function renderTabs() {
  const root = byId('tabs');
  root.replaceChildren(...tabs.map(path => {
   const tab = el('div');
   const select = button(path.split('/').at(-1),() => openFile(path));
   select.setAttribute('aria-current',String(path===active));
   select.title = path;
   const close = button('×',() => {
    tabs = tabs.filter(item => item!==path);
    if (active===path) openFile(tabs.at(-1) || null);
    else renderTabs();
   });
   close.setAttribute('aria-label','关闭 '+path);
   tab.append(select,close);
   return tab;
  }));
 }
 function fileContent(id, query = '') {
  return request(route('/artifacts/')+encodeURIComponent(id)+'/content'+query,{raw:true});
 }
 function showEditor(root, path, source, before, fallback) {
  const editor = el('iframe',undefined,'wb-monaco');
  editor.title='只读 Monaco 代码查看器';
  editor.src='/monitor/editor.html';
  editor.hidden=true;
  root.replaceChildren(fallback,editor);
  const extension=path.split('.').at(-1).toLowerCase();
  const language={py:'python',sql:'sql',json:'json',yaml:'yaml',yml:'yaml',md:'markdown',html:'html',
   js:'javascript',ts:'typescript',css:'css',xml:'xml',sh:'shell'}[extension] || 'plaintext';
  const events = new AbortController();
  const timeout=setTimeout(()=>events.abort(),8000);
  window.addEventListener('message',event=>{
   if (event.origin!==location.origin || event.source!==editor.contentWindow ||
       event.data?.channel!=='runtime-workbench-editor')return;
   if (event.data.type==='ready' && editor.isConnected) editor.contentWindow.postMessage({
    channel:'runtime-workbench-editor',type:'show',dark:host.classList.contains('wb-dark'),
    source,before,language
   },location.origin);
   if (event.data.type==='rendered' && editor.isConnected) {
    editor.hidden=false;
    fallback.remove();
   }
   if (event.data.type==='rendered'||event.data.type==='unavailable') {
    clearTimeout(timeout);
    events.abort();
   }
  },{signal:events.signal});
 }
 function lineCode(value, mode = '') {
  const code = el('div',undefined,'wb-lines');
  const lines = value.split('\n'), slice = lines.slice(0,4000);
  for (const [index,line] of slice.entries()) {
   const row = el('div',undefined,'wb-line');
   if (mode==='diff') row.classList.add(line.startsWith('+')?'wb-add':line.startsWith('-')?'wb-remove':'wb-neutral');
   row.append(el('span',index+1,'wb-line-number'));
   const content = el('code');
   if (mode==='diff' || line.length>2000) content.textContent = line;
   else {
    const blocks = line.split(/(<!--.*?-->|#[^\n]*|--[^\n]*|"(?:\\.|[^"\\])*"|'(?:\\.|[^'\\])*'|\b(?:def|import|from|for|in|return|class|if|else|while|try|except|with|as|print|async|await|SELECT|FROM|WHERE|JOIN|GROUP|BY|ORDER|INSERT|CREATE|TABLE|AND|OR|true|false|null|None|True|False)\b|\b\d+(?:\.\d+)?\b)/gi);
    blocks.forEach((part,index) => content.append(index%2===0 ? document.createTextNode(part) :
     el('span',part,/^(?:#|--|<!--)/.test(part)?'wb-comment':/^["']/.test(part)?'wb-string':/^\d/.test(part)?'wb-number':'wb-keyword')));
   }
   row.append(content);
   code.append(row);
  }
  if(lines.length>slice.length)code.append(el('p','预览显示前 4000 行。完整内容请下载。','wb-empty'));
  return code;
 }
 function isolatedHtml(value) {
  const template = el('template');
  template.innerHTML = value;
  const doc = template.content;
  doc.querySelectorAll('script, iframe, object, embed, link, meta, base, form, audio, video').forEach(node => node.remove());
  for(const node of doc.querySelectorAll('*')) for(const attribute of [...node.attributes])
   if(/^on/i.test(attribute.name) || /^(?:href|action|formaction|srcset|ping|xlink:href|background)$/i.test(attribute.name)
     || attribute.name==='src' && !/^data:image\/(?:png|jpeg|gif|webp);base64,/i.test(attribute.value))
    node.removeAttribute(attribute.name);
  const frame = el('iframe',undefined,'wb-report');
  frame.title = '隔离的 HTML 报告预览';
  frame.setAttribute('sandbox','');
  frame.srcdoc = '<!doctype html><meta charset="utf-8"><meta http-equiv="Content-Security-Policy" content="default-src \'none\'; img-src data:; style-src \'unsafe-inline\'; form-action \'none\'; base-uri \'none\'">'+template.innerHTML;
  return frame;
 }
 function markdown(value) {
  const article = el('article',undefined,'wb-markdown');
  let pre;
  for (const line of value.split('\n').slice(0,4000)) {
   if (line.startsWith('```')) {
    if (pre) pre = null;
    else {pre = el('pre');article.append(pre);}
   } else if (pre) pre.append(document.createTextNode(line+'\n'));
   else {
    const heading = /^(#{1,6})\s+(.+)$/.exec(line);
    if (heading) article.append(el('h'+heading[1].length,heading[2]));
    else if(line.trim())article.append(el('p',line));
   }
  }
  return article;
 }
 function showPatch(patch) {
  viewId++;
  releasePreview();
  selectedText = patch;
  byId('file-name').textContent = '实际工具补丁';
  byId('download').disabled = true;
  byId('copy').disabled = false;
  byId('code').replaceChildren(lineCode(patch,'diff'));
 }
 async function openFile(path, compare = false) {
  const current = ++viewId;
  releasePreview();
  active = path;
  diff = compare;
  selectedText = null;
  const entry = files.get(path), file = entry?.versions.at(-1);
  if (path && !tabs.includes(path)) tabs.push(path);
  renderTabs();
  tree();
  byId('file-name').textContent = path || '只读';
  byId('download').disabled = !file?.id;
  byId('pdf').hidden = !(file?.kind==='ARTIFACT'&&file.sourceRef?.startsWith('coding-node:')&&/\.html$/i.test(path));
  byId('copy').disabled = true;
  byId('diff').disabled = !entry || (entry.versions.length<2 && !entry.patch);
  byId('diff').textContent = compare?'显示文件':'版本对比';
  const root = byId('code');
  if (!file?.id || (compare && entry.patch)) {
   if (entry?.patch) {showPatch(entry.patch);return;}
   root.replaceChildren(el('p',path?'该操作尚无已归档文件内容。':'选择文件以查看内容。','wb-empty'));
   return;
  }
  root.replaceChildren(el('p','正在读取授权文件…','wb-empty'));
  try {
   const response = await fileContent(file.id);
   if (current!==viewId) return;
   const type = response.headers.get('Content-Type') || '';
   if (type.startsWith('image/') || type.includes('application/pdf')) {
    const blob = await response.blob();
    if (current!==viewId) return;
    objectUrl = URL.createObjectURL(blob);
    const media = type.startsWith('image/') ? el('img',undefined,'wb-image') : el('iframe',undefined,'wb-report');
    media.title = path;
    media.setAttribute('sandbox','');
    if (type.startsWith('image/')) media.alt = path;
    media.src = objectUrl;
    root.replaceChildren(media);
    return;
   }
   let value = await response.text();
   if (current!==viewId) return;
   if (compare && entry.versions.length>1) {
    const before = await (await fileContent(entry.versions.at(-2).id)).text();
    if (current!==viewId) return;
    selectedText = value;
    const sides = el('div',undefined,'wb-diff-sides');
    for(const [title,source] of [['上一快照',before],['当前快照',value]]) {
     const side = el('section');
     side.append(el('h4',title),lineCode(source));
     sides.append(side);
    }
    showEditor(root,path,value,before,sides);
   } else {
    if (path.endsWith('.json')) try {value = JSON.stringify(JSON.parse(value),null,2);} catch { /* Show source. */ }
    selectedText = value;
    if(/\.html?$/i.test(path)) root.replaceChildren(isolatedHtml(value));
    else if(/\.md$/i.test(path)) root.replaceChildren(markdown(value));
    else showEditor(root,path,value,undefined,lineCode(value));
   }
   byId('copy').disabled = false;
  } catch(error) {
   if (current===viewId) root.replaceChildren(el('p',error.message,'wb-empty'));
  }
 }
 async function log(item, key, card) {
  const id = item[key+'AssetId'];
  if (!id) return;
  const target = card.querySelector('[data-stream="'+key+'"]');
  if (!target) return;
  const scope = generation;
  try {
   async function readPage(offset) {
    const response=await fileContent(id,'?view=terminal&terminalOffset='+offset);
    const next=response.headers.get('X-Terminal-Next-Offset');
    return {value:await response.text(),next:next===null?null:Number(next)};
   }
   if (!terminalCache.has(id)) {
    const read = readPage(0);
    terminalCache.set(id,read);
    read.catch(()=>{if(scope===generation)terminalCache.delete(id);});
   }
   const page = await terminalCache.get(id);
   if (scope!==generation||!card.isConnected) return;
   const content = el('pre',page.value || '（空）');
   const actions = el('div',undefined,'wb-actions');
   if(page.next!==null)actions.append(button('加载更多',async()=>{
    const start=page.next;
    if(start===null)return;
    page.next=null;
    try{
     const next=await readPage(start);
     page.value+=next.value;
     page.next=next.next;
    }catch(error){page.next=start;target.append(el('p',error.message,'wb-muted'));return;}
    if(scope===generation&&card.isConnected)log(item,key,card);
   }));
   actions.append(button('复制已加载 '+key,()=>navigator.clipboard.writeText(page.value)),button('下载已加载 '+key,()=>{
    const url = URL.createObjectURL(new Blob([page.value],{type:'text/plain'})), link = el('a');
    link.href=url;link.download=key+'.txt';link.click();setTimeout(()=>URL.revokeObjectURL(url),1000);
   }));
   const root=byId('events'),follow=scrollFollowing(root);
   target.replaceChildren(el('strong',key),content,actions);
   if(follow)root.scrollTop=root.scrollHeight;
  } catch(error) {if(scope===generation&&card.isConnected)target.textContent=agentLabel(error.message);}
 }
 function terminal(events) {
  const root=byId('events');
  const records=new Map();
  for(const row of events) {
   if (!/^command\.(started|completed)$/.test(row.nativeEventType || '')) continue;
   const w=row.workbench||{}, id=w.recordId||row.command;
   if(!id)continue;
   records.set(id,{...records.get(id),recordId:id,startedAt:records.get(id)?.startedAt||eventTime(row),
    command:w.executable?[w.executable,w.arguments].filter(Boolean).join(' '):null,
    exitCode:row.exitCode,durationMs:row.durationMs,status:row.nativeEventType==='command.started'?'RUNNING':'COMPLETED'});
  }
  for(const item of values(detail?.executions)) {
   const id=item.recordId||item.executionId||item.command;
   if(id)records.set(id,{...records.get(id),...item,command:records.get(id)?.command ||
    (typeof item.command==='string'?item.command:null)});
  }
  const cards=[];
  for(const id of commandCards.keys())if(!records.has(id))commandCards.delete(id);
  for(const [id,item] of [...records].sort((left,right) => Date.parse(left[1].startedAt)-Date.parse(right[1].startedAt))) {
   const signature=JSON.stringify(item), previous=commandCards.get(id);
   if(previous?.signature===signature){cards.push(previous);continue;}
   const card=el('article',undefined,'wb-card wb-command');
   card.append(el('strong',item.command||'已记录命令','wb-command-title'));
   card.append(el('p',[item.status,item.exceptionSummary?'已捕获程序异常':null,Number.isFinite(item.exitCode)?'进程退出码 '+item.exitCode:null,
    Number.isFinite(item.durationMs)?item.durationMs+' ms':null].filter(Boolean).join(' · '),'wb-muted'));
   for(const key of ['stdout','stderr']) {
    const node=el('section',item[key+'AssetId']?'读取 '+key+'…':key+' · 尚无回执');
    node.dataset.stream=key;card.append(node);
   }
   let livePolling=false,pollTimer=null,started=false;
   async function pollOutput(){
    if(livePolling||!card.isConnected||!visible||candidateTerminal()
       ||item.status!=='RUNNING'||!/^[a-f0-9-]{36}$/.test(String(id)))return;
    livePolling=true;
    try{
     const streams=await Promise.allSettled(['stdout','stderr'].map(stream=>
      request(route('/terminal/')+encodeURIComponent(id)+'?stream='+stream)));
     if(!card.isConnected||!visible)return;
     const follow=scrollFollowing(root);
     for(const [index,result] of streams.entries()){
      const key=index===0?'stdout':'stderr';
      const target=card.querySelector('[data-stream="'+key+'"]');
      if(result.status==='fulfilled'){
       const value=result.value.text, current=target.querySelector('pre');
       if(current&&value.startsWith(current.textContent)) current.append(document.createTextNode(value.slice(current.textContent.length)));
       else target.replaceChildren(el('strong',key+' · 实时预览'),el('pre',value||'（暂未收到完整行）'));
      }
      else target.replaceChildren(el('strong',key),el('p',result.reason.message,'wb-muted'));
     }
     if(follow)root.scrollTop=root.scrollHeight;
    }finally{
     livePolling=false;
     if(card.isConnected&&visible)pollTimer=setTimeout(()=>{pollTimer=null;pollOutput();},2000);
    }
   }
   const entry={signature,card,at:Date.parse(item.startedAt)||Number.MAX_SAFE_INTEGER,start(){
    if(!started){started=true;log(item,'stdout',card);log(item,'stderr',card);}
    if(pollTimer===null)pollOutput();
   }};
   commandCards.set(id,entry);
   cards.push(entry);
  }
  return cards.sort((left,right)=>left.at-right.at);
 }
 function candidateTerminal(){
  return new URLSearchParams(location.search).get('diagnostics')==='true';
 }
 function render() {
  const events=[...rows.values()].sort((left,right)=>left.sequence-right.sequence);
  byId('connection').textContent = document.getElementById('connection').textContent;
  metrics(events);
  renderGuide(events);
  timings(events);
  inventory(events);
  void loadProject();
  for(const revision of conversation(events,terminal(events))) mergeFile(revision.path,null,revision);
  tree();
  renderTabs();
 }
 byId('autoscroll').onchange=()=>{
  if(byId('autoscroll').checked)byId('events').scrollTop=byId('events').scrollHeight;
 };
 byId('search').oninput=tree;
 byId('history').onclick=loadOlder;
 byId('copy').onclick=()=>{if(selectedText!==null)navigator.clipboard.writeText(selectedText).catch(error=>notice(error.message));};
 byId('download').onclick=()=>{const file=files.get(active)?.versions.at(-1);if(file)download(file).catch(error=>notice(error.message));};
 byId('pdf').onclick=async()=>{
  const file=files.get(active)?.versions.at(-1), action=byId('pdf');
  if(!file||action.hidden)return;
  action.disabled=true;
  try {
   const response=await request('/api/v1/report-exports/pdf',{body:{reportId:file.id},raw:true});
   const url=URL.createObjectURL(await response.blob()), link=el('a');
   link.href=url;link.download=file.fileName.replace(/\.html$/i,'.pdf');link.click();
   setTimeout(()=>URL.revokeObjectURL(url),1000);
  } catch(error) {notice(error.message);}
  finally {action.disabled=false;}
 };
 byId('diff').onclick=()=>openFile(active,!diff);
 byId('theme').onclick=()=>{
  const dark=host.classList.toggle('wb-dark');
  localStorage.setItem('runtime-monitor-wb-theme',dark?'dark':'light');
  byId('code').querySelector('.wb-monaco')?.contentWindow.postMessage({
   channel:'runtime-workbench-editor',type:'theme',dark
  },location.origin);
 };
 host.classList.toggle('wb-dark',localStorage.getItem('runtime-monitor-wb-theme')==='dark');
 byId('full').onclick=()=> (document.fullscreenElement===host?document.exitFullscreen():host.requestFullscreen()).catch(error=>notice(error.message));
 document.addEventListener('fullscreenchange',()=>byId('full').textContent=document.fullscreenElement===host?'退出全屏':'全屏');
 const separator=byId('divider');
 function resize(value) {
  const width=Math.min(70,Math.max(25,Math.round(value)));
  // Use named ratios so the monitor can keep its restrictive style CSP.
  const nearest=Math.round(width/5)*5;
  for(let size=25;size<=70;size+=5)host.classList.toggle('wb-ratio-'+size,nearest===size);
  separator.setAttribute('aria-valuenow',nearest);
 }
 separator.onpointerdown=event=>separator.setPointerCapture(event.pointerId);
 separator.onpointermove=event=>{
  if(!separator.hasPointerCapture(event.pointerId))return;
  const box=separator.parentElement.getBoundingClientRect();
  resize((event.clientX-box.left)/box.width*100);
 };
 separator.onkeydown=event=>{
  if(!['ArrowLeft','ArrowRight'].includes(event.key))return;
  event.preventDefault();
  resize(Number(separator.getAttribute('aria-valuenow'))+(event.key==='ArrowLeft'?-5:5));
 };
 const connectionObserver = new MutationObserver(()=>{if(visible)byId('connection').textContent=document.getElementById('connection').textContent;});
 connectionObserver.observe(document.getElementById('connection'),{childList:true,subtree:true,characterData:true});
 reset();
 return {
  reset, visible:value=>{visible=value;schedule();}, detail:value=>{detail=value;schedule();},
  events:value=>{rows=value;schedule();}, files:value=>{artifacts=value;schedule();}
 };
};
