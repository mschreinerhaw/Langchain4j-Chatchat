'use strict';
const candidate=new URLSearchParams(location.search).get('diagnostics')==='true';
const $=id=>document.getElementById(id),root=candidate?'/api/v1/coding-node-diagnostics':'/api/v1/coding-monitor',storage='runtime-coding-monitor-session';
const accountLabel=document.querySelector('.top .muted');
if($('account').parentElement!==accountLabel)accountLabel.append(document.createTextNode(' \u00b7 '),$('account'));
// Keep older cached page shells compatible during a container upgrade.
for(const [content,id,title] of [['timeline','timeline-panel','执行时间线'],['files','artifacts-panel','交付产物']]){
 const section=$(content).closest('.panel');if(section.tagName==='DETAILS')continue;
 const panel=document.createElement('details'),summary=textHeading(title);panel.id=id;panel.className='panel fold';section.replaceWith(panel);panel.append(summary,...section.childNodes);panel.querySelector('h2')?.remove();
}
function textHeading(title){const summary=document.createElement('summary');summary.textContent=title;return summary;}
const terminalStatuses=new Set(['COMPLETED','PARTIAL','FAILED','CANCELLED','BUDGET_EXCEEDED']);
const taskKey=row=>row.runId+'\0'+row.taskId;
const canStop=row=>!candidate&&!terminalStatuses.has(row.status);
const stopPending=row=>row.stopPending===true||row.cancellationRequested===true||['CANCEL_REQUESTED','DEADLINE_EXCEEDED'].includes(row.lastError)||row.executionControl?.stopReason!=null;
const reconciliationPending=row=>row.lastError==='EXECUTION_OUTCOME_UNKNOWN'||row.reasonCode==='EXECUTION_OUTCOME_UNKNOWN';
let visibleRows=[],stopBusy=false,listGeneration=0;const checkedTasks=new Map(),stopResults=new Map();
if(candidate)$('stop-toolbar').hidden=true;
else {
 const filter=$('filters').elements.status;
 const running=filter.querySelector('option[value="RUNNING"]');
 running.value='ACTIVE';
 running.after(new Option('\u505c\u6b62\u5f85\u786e\u8ba4','STOPPING'));
}
const labels={SEALED_PENDING_VALIDATION:"Native sealed; awaiting acceptance",CREATED:'已创建',RUNNING:'执行中',COMPLETED:'已完成',PARTIAL:'部分完成',FAILED:'失败',CANCELLED:'已取消',BUDGET_EXCEEDED:'超时 / 资源限制',TASK_STARTED:'任务开始',MODEL_REQUEST_STARTED:'模型请求',MODEL_REQUEST_COMPLETED:'模型回执',TOOL_STARTED:'工具开始',TOOL_COMPLETED:'工具完成',FILE_CHANGED:'文件修改',COMMAND_STARTED:'命令执行',COMMAND_COMPLETED:'执行回执',ERROR_OCCURRED:'执行失败',REPAIR_ATTEMPTED:'修复证据',ARTIFACT_UPLOADED:'成果上传',DELIVERY_VALIDATED:'Java 验收',TASK_COMPLETED:'任务完成',TASK_FAILED:'任务失败',TASK_CANCELLED:'任务取消',OBSERVATION:'执行记录'};
const progressLabels={MODEL_REQUEST_STARTED:'已发出模型请求，等待响应',MODEL_REQUEST_COMPLETED:'已收到模型响应',TOOL_STARTED:'工具执行中',TOOL_COMPLETED:'已收到工具结果',COMMAND_STARTED:'命令执行中',COMMAND_COMPLETED:'已收到命令回执',ARTIFACT_UPLOADED:'已上传产物，等待 Java 验收',DELIVERY_VALIDATED:'Java 已完成验收'};
let token=sessionStorage.getItem(storage)||'',page=0,total=0,selected=null,events=new Map(),cursor=0,stream=null,refreshTimer=null,objectUrl=null;
const text=(tag,value,cls)=>{const n=document.createElement(tag);n.textContent=value??'—';if(cls)n.className=cls;return n;};
const date=value=>{const t=typeof value==='number'?value:Date.parse(value);return Number.isFinite(t)?new Date(t).toLocaleString('zh-CN',{hour12:false}):'—';};
const number=value=>typeof value==='number'&&Number.isFinite(value)?value.toLocaleString('zh-CN'):'未提供';
const duration=ms=>typeof ms==='number'&&Number.isFinite(ms)?ms>=60000?`${Math.floor(ms/60000)} 分 ${Math.floor(ms%60000/1000)} 秒`:`${(ms/1000).toFixed(1)} 秒`:'未提供';
const elapsed=row=>{const start=Date.parse(row.startedAt||row.createdAt),end=row.endedAt?Date.parse(row.endedAt):Date.now();return Number.isFinite(start)&&Number.isFinite(end)?duration(Math.max(0,end-start)):'—';};
const notice=message=>{$('notice').textContent=message||'';};
function signOut(message){checkedTasks.clear();visibleRows=[];token='';sessionStorage.removeItem(storage);selected=null;stopStream();$('login').hidden=false;$('list').hidden=true;$('detail').hidden=true;$('logout').hidden=true;$('account').textContent='';notice(message);}
async function request(path,{body,raw=false}={}){
 const response=await fetch(path,{method:body===undefined?'GET':'POST',headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body===undefined?{}:{'Content-Type':'application/json'})},body:body===undefined?undefined:JSON.stringify(body),cache:'no-store'});
 if(response.status===401){signOut('登录状态已失效，请重新认证。');throw Error('请重新登录');}
 if(raw){if(!response.ok)throw Error(response.status===403?'无权访问此文件':`读取失败 (${response.status})`);return response;}
 const value=await response.json();if(!response.ok||value.code&&value.code!==200)throw Error(value.message||`请求失败 (${response.status})`);return value.data??value;
}
async function authenticate(){const user=await request('/api/v1/enterprise/auth/me');$('account').textContent=user.displayName||user.username||'已登录';$('login').hidden=true;$('logout').hidden=false;await showList();}
$('login-form').onsubmit=async event=>{event.preventDefault();notice('');const form=event.currentTarget;try{const user=await request('/api/v1/enterprise/auth/login',{body:{username:form.username.value,password:form.password.value}});form.password.value='';if(!user.token)throw Error('Java 服务未返回登录凭据');token=user.token;sessionStorage.setItem(storage,token);await authenticate();}catch(error){notice(error.message);}};
$('logout').onclick=()=>signOut('已退出监控页面。');
function badge(value,validation,pending,reconciling,reason){
 if(!terminalStatuses.has(value)&&pending)return text('span','\u505c\u6b62\u5f85\u786e\u8ba4','badge STOPPING');
 if(value==='RUNNING'&&reconciling)return text('span','\u6267\u884c\u5f85\u5bf9\u8d26','badge STOPPING');
 if(value==='BUDGET_EXCEEDED'&&reason==='DEADLINE_EXCEEDED')return text('span','任务总时限到期','badge '+value);
 return text('span',value==='COMPLETED'&&validation==='INCONCLUSIVE'?'\u4ea4\u4ed8\u5df2\u767b\u8bb0':labels[value]||value,'badge '+value);
}
function stopStream(){if(stream)stream.abort();stream=null;clearTimeout(refreshTimer);refreshTimer=null;}
async function showList(){selected=null;stopStream();$('detail').hidden=true;$('list').hidden=false;await loadList();}
$('back').onclick=()=>showList().catch(error=>notice(error.message));
$('filters').onsubmit=event=>{event.preventDefault();page=0;checkedTasks.clear();loadList().catch(error=>notice(error.message));};
$('refresh').onclick=()=>loadList().catch(error=>notice(error.message));
$('previous').onclick=()=>{page=Math.max(0,page-1);checkedTasks.clear();loadList().catch(error=>notice(error.message));};
$('next').onclick=()=>{page++;checkedTasks.clear();loadList().catch(error=>notice(error.message));};
async function loadNodes(){
 if(!$('nodes-panel'))return;
 try{const value=await request(root+'/scheduler/nodes');$('nodes-panel').hidden=value.engine!=='temporal';$('nodes').replaceChildren();
  for(const node of value.nodes||[])$('nodes').append(facts([['Node',node.nodeId],['Status',node.online?'ONLINE':'OFFLINE'],['Native slots',`${node.activeWorkers??'--'} / ${node.maxWorkers??'--'}`],['Cline memory',node.workerMemoryBytes==null?'--':`${(node.workerMemoryBytes/1048576).toFixed(1)} MiB`],['Cline CPU time',node.workerCpuTimeNanos==null?'--':`${(node.workerCpuTimeNanos/1e9).toFixed(1)} s`]]));
 }catch{ $('nodes-panel').hidden=true; }
}
async function loadList(){
 if(!token||selected)return;void loadNodes();const generation=++listGeneration,accountToken=token,filter=$('filters'),params=new URLSearchParams({page:String(page),size:'20',name:filter.elements.namedItem('name').value,status:filter.status.value});
 if(filter.from.value)params.set('from',String(new Date(filter.from.value).getTime()));if(filter.to.value)params.set('to',String(new Date(filter.to.value).getTime()));
 const result=await request(root+'/tasks?'+params);if(selected||generation!==listGeneration||accountToken!==token)return;total=result.total;visibleRows=result.items;for(const key of checkedTasks.keys())if(!visibleRows.some(row=>taskKey(row)===key&&canStop(row)))checkedTasks.delete(key);$('rows').replaceChildren();
 for(const row of result.items){const tr=document.createElement('tr'),title=document.createElement('td'),link=text('button',row.name,'link');link.onclick=()=>openTask(row.runId,row.taskId).catch(error=>notice(error.message));title.append(link,text('small',row.taskId));const select=document.createElement('td'),checkbox=document.createElement('input');checkbox.type='checkbox';checkbox.disabled=!canStop(row)||stopBusy;checkbox.checked=checkedTasks.has(taskKey(row));checkbox.setAttribute('aria-label','\u9009\u62e9\u4efb\u52a1 '+row.taskId);checkbox.onchange=()=>{if(checkbox.checked)checkedTasks.set(taskKey(row),row);else checkedTasks.delete(taskKey(row));updateSelection();};select.append(checkbox);tr.append(select,title);
  const submitter=text('td',row.submitterUsername||row.submitterUserId||'—');
  if(row.submitterUsername&&row.submitterUserId)submitter.title=row.submitterUserId;
  tr.append(submitter);
  const times=document.createElement('td');times.append(text('span',date(row.createdAt)),text('small','开始 '+date(row.startedAt)));tr.append(times);
  const state=document.createElement('td');state.append(badge(row.modelRecoveryState||row.status,row.validationStatus,stopPending(row),reconciliationPending(row),row.lastError),text('small',row.currentAction));tr.append(state,text('td',row.lastError||'—'),text('td',number(row.modelRequests)),text('td',row.tokens==null&&row.confirmedTokenLowerBound>0?'Confirmed '+number(row.confirmedTokenLowerBound):number(row.tokens)),text('td',elapsed(row)));const controls=document.createElement('td');if(canStop(row)){const button=text('button',stopPending(row)?'\u91cd\u8bd5\u505c\u6b62':'\u505c\u6b62','danger stop-task');button.disabled=stopBusy;button.onclick=()=>stopTasks([row]);controls.append(button);}if(stopResults.has(taskKey(row)))controls.append(text('small',stopResults.get(taskKey(row))));tr.append(controls);$('rows').append(tr);}updateSelection();
 $('empty').hidden=result.items.length>0;$('page').textContent=`第 ${page+1} 页 · 共 ${total} 个任务`;$('previous').disabled=page===0;$('next').disabled=(page+1)*20>=total;
 notice(result.projectionLagging?'监控查询投影正在补读；执行仍由原任务日志控制。':'');
}
function route(suffix=''){return root+'/tasks/'+encodeURIComponent(selected.runId)+'/'+encodeURIComponent(selected.taskId)+suffix;}
async function openTask(runId,taskId){
 stopStream();selected={runId,taskId};events=new Map();cursor=0;$('list').hidden=true;$('detail').hidden=false;notice('');
 $('timeline-panel').open=false;$('artifacts-panel').open=false;
 await loadDetail();if(!selected)return;await loadEvents(Math.max(0,(selected.outcome.lastEventSequence||0)-64));await loadFiles();startStream();
}
function facts(values){const dl=document.createElement('dl');dl.className='facts';for(const [name,value]of values){const div=document.createElement('div');div.append(text('dt',name),text('dd',value));dl.append(div);}return dl;}
function taskProgress(task,rows){
 const out=task.outcome;
 if(terminalStatuses.has(out.status))return labels[out.status];
 if(stopPending(out))return '正在停止任务，等待执行器确认';
 if(task.modelWait)return task.modelWait.resumeRequestedAt?'正在恢复模型任务':'等待模型服务恢复';
 if(reconciliationPending(out))return '正在核对上一次执行结果';
 if(out.status==='CREATED')return '等待调度';
 const active=rows.findLast(row=>Object.hasOwn(progressLabels,row.type));
 if(active)return progressLabels[active.type];
 if(out.usage?.consumed?.modelCalls>0||out.usage?.consumed?.toolCalls>0)return '任务执行中，等待新的业务进度';
 const activity=task.workflow?.pendingActivities?.find(row=>row.attempt>1);
 if(activity)return `等待首个模型请求 · 调度第 ${activity.attempt} 次尝试`;
 if(task.workflow?.pendingActivities?.some(row=>row.state==='PENDING_ACTIVITY_STATE_SCHEDULED'))return '等待调度活动启动';
 return task.sessionId?'会话已分配，等待首个模型请求':'Worker 已接手，正在建立 Cline 会话';
}
function renderProgress(){
 if(!selected?.outcome)return;
 const rows=[...events.values()].sort((a,b)=>a.sequence-b.sequence);
 const current=$('overview').querySelector('.current-action');
 const line='当前阶段：'+taskProgress(selected,rows);
 if(current)current.textContent=line;
 else $('overview').append(text('p',line,'current-action'));
}
async function loadDetail(){
 if(!selected)return;const key=selected.runId+'\0'+selected.taskId,result=await request(route());if(!selected||key!==selected.runId+'\0'+selected.taskId)return;
 const openErrors=expandedErrors($('overview'));
 selected={...selected,...result,modelWait:result.modelWait??null};
 const out=result.outcome;
 const status=result.modelWait?(result.modelWait.resumeRequestedAt?'RECOVERING_MODEL':'WAITING_MODEL'):out.status;
 $('overview').replaceChildren(text('h1',result.name),badge(status,out.validationStatus,stopPending(out),reconciliationPending(out),out.reasonCode));
 renderProgress();
 const validationLabels={NOT_RUN:'尚未验收',PASSED:'已通过',FAILED:'未通过',INCONCLUSIVE:'已记录，结论未确定'};
 $('overview').append(facts([['创建时间',date(out.createdAt)],['启动时间',date(out.startedAt)],['已执行时间',elapsed(out)],['模型请求',number(out.usage?.consumed?.modelCalls)],['Java 验收',validationLabels[out.validationStatus||'NOT_RUN']||out.validationStatus]]));
 const technicalOpen=$('overview').dataset.technicalOpen==='true',technical=document.createElement('details');
 technical.open=technicalOpen;
 technical.ontoggle=()=>{if(technical.isConnected)$('overview').dataset.technicalOpen=String(technical.open);};
 technical.append(textHeading('技术详情'),facts([['Task ID',result.taskId],['Run ID',result.runId],['Cline Session',result.sessionId||'未建立']]));
 if(result.workflow)technical.append(facts([['Workflow ID',result.workflowId||result.workflow.workflowId],['Temporal',result.workflow.workflowStatus||result.workflow.availability],['Node',result.nodeId||'QUEUED'],['Execution Epoch',result.executionEpoch||'--']]));
 if(!candidate&&result.modelWait)renderModelWait(result.modelWait);
 if(!candidate&&!terminalStatuses.has(out.status)){const stop=text('button',stopPending(out)?'\u91cd\u8bd5\u505c\u6b62':'\u505c\u6b62\u4efb\u52a1','danger');stop.disabled=stopBusy;stop.onclick=()=>stopTasks([result]);$('overview').append(stop);}
 $('overview').append(technical);
 if(candidate&&typeof out.fixtureValidationPassed==='boolean')$('overview').append(facts([['Independent fixture verification',out.fixtureValidationPassed?'PASSED':'FAILED']]));
 const failure=out.status==='FAILED'&&failedModelReceipts(result.modelReceipts).at(-1);
 if(failure)$('overview').append(text('p','模型调用失败：'+modelErrorDetail(failure),'error'));
 const original=failure?.providerErrorMessage?failure:receiptRows(result.clineModelErrors)[0];
 if(out.status==='FAILED')appendError($('overview'),original,'latest',openErrors);
 renderModels(result.modelReceipts,result.requestedReasoningEffort);renderExecutions(result.executions);renderRepairs();
}
function renderModelWait(wait){
 const overview=$('overview');
 overview.append(facts([['模型异常',wait.reason],['开始等待',date(wait.waitingSince)]]));
 if(wait.resumeRequestedAt)return;
 const resume=text('button','恢复模型任务');
 resume.onclick=async()=>{
  const url=route('/resume-model');resume.disabled=true;
  try{await request(url,{method:'POST'});if(selected&&route('/resume-model')===url)await loadDetail();}
  catch(error){notice(error.message);resume.disabled=false;}
 };
 overview.append(resume);
}
async function loadEvents(after=0){const data=await request(route('/events')+'?afterSequence='+after+'&limit=128');mergeEvents(data.events);}
function mergeEvents(rows){for(const row of rows||[]){if(!Number.isSafeInteger(row.sequence))continue;events.set(row.sequence,row);cursor=Math.max(cursor,row.sequence);}if(events.size>2000){const keys=[...events.keys()].sort((a,b)=>a-b);for(const key of keys.slice(0,events.size-2000))events.delete(key);}renderTimeline();renderRepairs();}
function detailButton(assetId,label='查看原始回执'){const button=text('button',label);button.onclick=()=>preview(assetId,label).catch(error=>notice(error.message));return button;}
function renderTimeline(){
 const fragment=document.createDocumentFragment(),rows=[...events.values()].sort((a,b)=>a.sequence-b.sequence);
 for(const row of rows){const item=document.createElement('article');item.className='event';item.append(text('time',date(row.occurredAt)));const body=document.createElement('div');body.append(text('strong',labels[row.type]||row.type),text('p',row.summary||row.nativeEventType));
  const details=document.createElement('details');details.append(text('summary',`事件 #${row.sequence} · ${row.nativeEventType||'Runtime'}`));details.append(text('pre',JSON.stringify(row,null,2)));if(row.detailAssetId)details.append(detailButton(row.detailAssetId));body.append(details);item.append(body);fragment.append(item);}
 $('timeline').replaceChildren(fragment);if(!rows.length)$('timeline').append(text('p','尚未收到执行事件。'));$('history').disabled=rows.length===0||rows[0].sequence<=1;
 renderProgress();
}
$('history').onclick=async()=>{try{const oldest=Math.min(...events.keys());await loadEvents(Math.max(0,oldest-65));}catch(error){notice(error.message);}};
function startStream(){
 if(candidate){const controller=new AbortController();stream=controller;$('connection').textContent='Candidate polling (3s)';const tick=async()=>{if(controller.signal.aborted||!selected)return;try{await loadEvents(cursor);await loadDetail();await loadFiles();}catch(error){notice(error.message);}if(!controller.signal.aborted)refreshTimer=setTimeout(tick,3000);};tick();return;}

 stopStream();if(!selected||!token)return;const controller=new AbortController();stream=controller;const url=route('/events/stream')+'?afterSequence='+cursor;scheduleDetail();
 (async()=>{try{
  $('connection').textContent='连接中';const response=await fetch(url,{headers:{Authorization:'Bearer '+token,'Last-Event-ID':String(cursor)},signal:controller.signal,cache:'no-store'});
  if(response.status===401){signOut('登录状态已失效，请重新认证。');return;}if(!response.ok)throw Error('增量连接失败');$('connection').textContent='实时更新';
  const reader=response.body.getReader(),decoder=new TextDecoder();let pending='';
  for(;;){const {value,done}=await reader.read();if(done)break;pending+=decoder.decode(value,{stream:true}).replaceAll('\r\n','\n');let split;
   while((split=pending.indexOf('\n\n'))!==-1){const block=pending.slice(0,split);pending=pending.slice(split+2);const lines=block.split('\n'),type=lines.find(line=>line.startsWith('event:'))?.slice(6).trim(),raw=lines.filter(line=>line.startsWith('data:')).map(line=>line.slice(5).trim()).join('\n');
    if(type==='authentication-required'){signOut('登录状态已失效，请重新认证。');return;}
    if(raw&&type==='coding-event'){mergeEvents([JSON.parse(raw)]);scheduleDetail();}
   }
  }
  $('connection').textContent='历史已补读';
 }catch(error){if(controller.signal.aborted)return;$('connection').textContent='连接中断，按事件序号补读';}
 finally{if(!controller.signal.aborted&&selected&&token)setTimeout(()=>{if(stream===controller)startStream();},2000);}
 })();
}
function scheduleDetail(delay=1000){
 if(refreshTimer!==null)return;
 const activeStream=stream;
 refreshTimer=setTimeout(async()=>{
  refreshTimer=null;
  try{await loadDetail();}catch(error){if(stream===activeStream)notice(error.message);}
  if(stream===activeStream&&selected?.outcome&&!terminalStatuses.has(selected.outcome.status))scheduleDetail(5000);
 },delay);
}
function receiptRows(value){if(Array.isArray(value))return value;return value&&typeof value==='object'?Object.values(value).filter(row=>row&&typeof row==='object'):[];}
const reasoningLabels={off:'\u5173\u95ed',auto:'\u81ea\u52a8',none:'\u5173\u95ed',minimal:'\u6781\u7b80',low:'\u4f4e',medium:'\u4e2d',high:'\u9ad8',xhigh:'\u6781\u9ad8',max:'max',no_think:'no_think'};
function modelErrorDetail(row){
 const http=Number.isInteger(row.httpStatus)&&row.httpStatus>=400?`HTTP ${row.httpStatus}`:
  row.httpStatus===null?'未收到上游 HTTP 响应':'';
 return [http,...new Set([row.providerErrorCode??row.errorCode,row.providerErrorType].filter(value=>value!=null&&value!==''))]
  .filter(value=>value!=null&&value!=='').join(' · ')||'未记录状态码或错误码';
}
function originalErrorText(row){
 const message=row?.providerErrorMessage??row?.message;
 return message?(message+(row.providerErrorMessageTruncated||row.messageTruncated?'\n[消息已截断]':'')):'';
}
function expandedErrors(container){
 return new Set([...container.querySelectorAll('details[data-error-key][open]')].map(element=>element.dataset.errorKey));
}
function appendError(container,row,id,expanded){
 const message=originalErrorText(row);
 if(!message)return;
 const key=JSON.stringify([selected?.runId,selected?.taskId,id]);
 const details=document.createElement('details');
 details.dataset.errorKey=key;
 details.open=expanded.has(key);
 details.append(text('summary','错误','error'),text('pre',message,'error'));
 container.append(details);
}
function distinctModelReceipts(value){
 const unique=new Map();
 for(const row of receiptRows(value)){
  const id=row.requestId||[row.attemptId,row.operationId].join(':');
  unique.set(id,row);
 }
 return [...unique.values()];
}
function failedModelReceipts(value){
 return distinctModelReceipts(value).filter(row=>(row.status||row.state)==='FAILED'||row.httpStatus>=400)
  .sort((left,right)=>String(left.finishedAt||left.startedAt||'').localeCompare(String(right.finishedAt||right.startedAt||'')));
}
const reasoningUnknown='\u672a\u8bb0\u5f55';
function renderModels(value,taskReasoning){
 const rows=distinctModelReceipts(value),openErrors=expandedErrors($('model-rows'));$('model-rows').replaceChildren();
 function aggregate(field){let sum=0,unknown=0;for(const row of rows){const value=row.usage?.[field];if(typeof value==='number'&&Number.isFinite(value))sum+=value;else unknown++;}return unknown?`${sum.toLocaleString()} 已确认 · ${unknown} 次未提供`:number(sum);}
 $('usage').replaceChildren(facts([['实际模型请求',number(rows.length)],['输入 Token',rows.length?aggregate('inputTokens'):'未提供'],['输出 Token',rows.length?aggregate('outputTokens'):'未提供'],['累计请求耗时',rows.length&&rows.every(row=>typeof (row.durationMs??row.durationMillis)==='number')?duration(rows.reduce((sum,row)=>sum+(row.durationMs??row.durationMillis),0)):'未提供']]));
 $('usage').append(facts([['\u4efb\u52a1\u601d\u8003\u5f3a\u5ea6',reasoningLabels[taskReasoning]||reasoningUnknown]]));
 for(const row of rows){const usage=row.usage||{},tr=document.createElement('tr'),model=document.createElement('td');model.append(text('span',row.providerModel||row.model||row.selectedModel||'未提供'),text('small',row.requestId||row.operationId));
  if(row.gatewayRequestId)model.append(text('small','Gateway '+row.gatewayRequestId));
  if(row.providerRequestId)model.append(text('small','上游请求 ID '+row.providerRequestId));
  if(row.modelAttemptId)model.append(text('small',row.modelAttemptId));
  const total=usage.totalTokens??(typeof usage.inputTokens==='number'&&typeof usage.outputTokens==='number'?usage.inputTokens+usage.outputTokens:null);
  const state=row.status||row.state||'STARTED',status=text('td',state);
  if(state==='FAILED'){
   status.append(text('small',modelErrorDetail(row)));
   appendError(status,row,row.requestId||row.operationId,openErrors);
   const timing=row.responseTiming;
   if(timing && typeof timing.headersMs==='number'){
    status.append(text('small',`响应头 ${duration(timing.headersMs)}`));
    if(typeof timing.firstSseDataMs==='number')status.append(text('small',`首个 SSE 数据 ${duration(timing.firstSseDataMs)}`));
    if(typeof timing.idleAfterLastBodyMs==='number')status.append(text('small',`末次数据后 ${duration(timing.idleAfterLastBodyMs)}`));
   }
  }
  const effective=row.reasoningEffort==='off' && row.requestedReasoningEffort && row.requestedReasoningEffort!=='off'
   ? '\u81ea\u52a8\u5173\u95ed' : reasoningLabels[row.reasoningEffort]||reasoningUnknown;
  tr.append(model,status,text('td',`${reasoningLabels[row.requestedReasoningEffort]||reasoningUnknown} / ${effective}`),text('td',number(usage.inputTokens)),text('td',number(usage.outputTokens)),text('td',number(total)),text('td',`读 ${number(usage.cacheReadTokens)} / 写 ${number(usage.cacheWriteTokens)}`),text('td',duration(row.durationMs??row.durationMillis)));$('model-rows').append(tr);}
}
function renderExecutions(value){$('executions').replaceChildren();for(const row of receiptRows(value)){const box=document.createElement('details');box.append(text('summary',row.command||row.executionId||row.toolCallId||'执行回执'),text('pre',JSON.stringify(row,null,2)));for(const output of Array.isArray(row.output)?row.output:row.output?[row.output]:[]){if(output.query)box.append(text('h4','Command'),text('pre',output.query));if(output.result)box.append(text('h4','Native command output'),text('pre',output.result));}if(row.detailAssetId)box.append(detailButton(row.detailAssetId,'查看原始命令回执'));for(const stream of ['stdout','stderr'])if(row[stream+'AssetId'])box.append(detailButton(row[stream+'AssetId'],stream));for(const source of row.sourceSnapshots||[])if(source.assetId)box.append(detailButton(source.assetId,source.path));if(row.exceptionSummary)box.append(text('p',row.exceptionSummary,'error'));$('executions').append(box);}if(!$('executions').children.length)$('executions').append(text('p','尚无已记录的执行回执；源码按产物清单按需读取。'));}
function renderRepairs(){
 if(!selected)return;const openErrors=expandedErrors($('repairs'));$('repairs').replaceChildren();const errors=[...events.values()].filter(row=>row.type==='ERROR_OCCURRED');
 const modelErrors=failedModelReceipts(selected.modelReceipts);
 for(const row of modelErrors){
  const box=document.createElement('article');
  box.append(text('p',`模型调用失败 · ${row.providerModel||row.model||row.selectedModel||'未提供'} · ${modelErrorDetail(row)}`,'error'));
  box.append(facts([['发生时间',date(row.finishedAt||row.startedAt)],['请求 ID',row.requestId||row.operationId],
   ['上游请求 ID',row.providerRequestId],['Gateway 请求 ID',row.gatewayRequestId],['Cline Session',row.sessionId]]));
  appendError(box,row,row.requestId||row.operationId,openErrors);
  $('repairs').append(box);
 }
 const clineErrors=receiptRows(selected.clineModelErrors);
 for(const row of clineErrors){
  const box=document.createElement('article');
  appendError(box,row,`event:${row.sequence}`,openErrors);
  box.append(facts([['原始错误码',row.code],['发生时间',date(row.occurredAt)],['Cline Session',row.sessionId],['事件序号',row.sequence]]));
  $('repairs').append(box);
 }
 for(const error of errors){const box=document.createElement('article');box.append(text('p',error.errorSummary||error.summary,'error'));if(error.detailAssetId)box.append(detailButton(error.detailAssetId,'查看完整异常与对应执行'));$('repairs').append(box);}
 const repairs=receiptRows(selected.repairs).filter(row=>row.verified===true&&row.failureEventId&&row.editEventId&&row.executionEventId);
 for(const repair of repairs){const box=document.createElement('article');box.append(text('strong','已核验修复（同一命令重跑成功）'),text('p',repair.exceptionSummary||'异常后修改源码并重跑'),text('pre',JSON.stringify(repair,null,2)));for(const [key,label] of [['failureStdoutAssetId','异常 stdout'],['failureStderrAssetId','异常 stderr'],['rerunStdoutAssetId','重跑输出']])if(repair[key])box.append(detailButton(repair[key],label));$('repairs').append(box);}
 if(!errors.length&&!repairs.length&&!modelErrors.length&&!clineErrors.length)$('repairs').append(text('p','暂无已记录的异常或修复证据。'));else if(!repairs.length)$('repairs').append(text('p','尚未建立经核验的失败—修改—再次执行关联。'));
}
async function loadFiles(){
 if(!selected)return;const key=selected.runId+'\0'+selected.taskId,result=await request(route('/artifacts'));if(!selected||key!==selected.runId+'\0'+selected.taskId)return;
 $('files').replaceChildren();$('delivery-state').textContent='Java 验收：'+(result.validationStatus||'NOT_RUN')+' · 文件状态由 Java 登记，生成不代表已验收。';
 if(candidate)$('delivery-state').textContent='Candidate: Native sealed inventory; preview checks SHA-256 against the local sealed file. Not registered as a formal Java delivery.';
 for(const file of result.files||[]){const item=document.createElement('article');item.className='file';const name=document.createElement('div');name.append(text('strong',file.fileName),text('small',`${file.kind} · ${file.state} · ${number(file.size)} 字节`),text('small','SHA-256 '+file.sha256));const actions=document.createElement('div');
  const view=text('button','预览');view.onclick=()=>preview(file.id,file.fileName).catch(error=>notice(error.message));const download=text('button','下载');download.onclick=()=>downloadFile(file).catch(error=>notice(error.message));actions.append(view,download);item.append(name,actions);$('files').append(item);}
 if(!$('files').children.length)$('files').append(text('p','尚无 Java 已登记文件。'));
}
$('refresh-files').onclick=()=>loadFiles().catch(error=>notice(error.message));
async function preview(id,name){const response=await request(route('/artifacts/')+encodeURIComponent(id)+'/content',{raw:true});$('preview-title').textContent=name;$('preview-body').replaceChildren();if(objectUrl)URL.revokeObjectURL(objectUrl);objectUrl=null;
 if(response.headers.get('Content-Type')?.startsWith('image/png')){objectUrl=URL.createObjectURL(await response.blob());const img=document.createElement('img');img.alt=name;img.src=objectUrl;$('preview-body').append(img);}else $('preview-body').append(text('pre',await response.text()));$('preview').showModal();}
async function downloadFile(file){const response=await request(route('/artifacts/')+encodeURIComponent(file.id)+'/content?download=true',{raw:true}),url=URL.createObjectURL(await response.blob()),link=document.createElement('a');link.href=url;link.download=file.fileName;link.click();setTimeout(()=>URL.revokeObjectURL(url),1000);}
$('close-preview').onclick=()=>{$('preview').close();if(objectUrl)URL.revokeObjectURL(objectUrl);objectUrl=null;};
setInterval(()=>{if(token&&!selected&&!stopBusy&&!$('list').hidden)loadList().catch(error=>notice(error.message));},15000);
if(token)authenticate().catch(error=>signOut(error.message));

function updateSelection(){
 const eligible=visibleRows.filter(canStop);$('select-all').disabled=stopBusy||eligible.length===0;$('select-all').checked=eligible.length>0&&eligible.every(row=>checkedTasks.has(taskKey(row)));$('select-all').indeterminate=checkedTasks.size>0&&!$('select-all').checked;
 $('stop-selected').disabled=stopBusy||checkedTasks.size===0;$('selection-count').textContent=checkedTasks.size?'已选择 '+checkedTasks.size+' 个本页任务':'未选择任务';
}
$('select-all').onchange=event=>{checkedTasks.clear();if(event.target.checked)for(const row of visibleRows.filter(canStop))checkedTasks.set(taskKey(row),row);loadList().catch(error=>notice(error.message));};
$('stop-selected').onclick=()=>stopTasks([...checkedTasks.values()]);
async function stopTasks(rows){
 if(stopBusy||candidate||!rows.length)return;
 const names=rows.map(row=>(row.name||row.taskId).slice(0,80)+' ['+row.taskId.slice(-12)+']').join('\n');
 if(!window.confirm('停止所选 '+rows.length+' 个任务？将终止任务执行，保留历史记录及已有产物。\n\n'+names))return;
 const accountToken=token;stopBusy=true;updateSelection();let index=0,finished=0,pending=0,failed=0;
 const progress=()=>{$('stop-result').textContent=`已处理 ${finished}/${rows.length} · 停止待确认 ${pending} · 失败 ${failed}`;};progress();
 try{
  await Promise.all(Array.from({length:Math.min(2,rows.length)},async()=>{
   while(index<rows.length&&token&&token===accountToken){const row=rows[index++];
    try{const result=await request(root+'/tasks/'+encodeURIComponent(row.runId)+'/'+encodeURIComponent(row.taskId)+'/cancel',{body:{}});const waiting=result.stopState!=='TERMINAL';if(waiting)pending++;stopResults.set(taskKey(row),waiting?'\u505c\u6b62\u5f85\u786e\u8ba4\uff0c\u53ef\u91cd\u8bd5':labels[result.outcome.status]||result.outcome.status);checkedTasks.delete(taskKey(row));}
    catch(error){failed++;stopResults.set(taskKey(row),error.message);}
    finished++;progress();
   }
  }));
 }finally{stopBusy=false;updateSelection();if(token&&token===accountToken){try{if(selected)await loadDetail();else await loadList();}catch(error){notice(error.message);}progress();}}
}
