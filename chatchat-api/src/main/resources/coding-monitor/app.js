'use strict';
const candidate=new URLSearchParams(location.search).get('diagnostics')==='true';
const $=id=>document.getElementById(id),root=candidate?'/api/v1/coding-node-diagnostics':'/api/v1/coding-monitor',storage='runtime-coding-monitor-session';
const accountLabel=document.querySelector('.top .muted');
if(accountLabel&&$('account').parentElement!==accountLabel)accountLabel.append(document.createTextNode(' \u00b7 '),$('account'));
// Keep older cached page shells compatible during a container upgrade.
for(const [content,id,title] of [['timeline','timeline-panel','执行时间线'],['files','artifacts-panel','交付产物']]){
 const section=$(content).closest('.panel');if(section.tagName==='DETAILS')continue;
 const panel=document.createElement('details'),summary=textHeading(title);panel.id=id;panel.className='panel fold';section.replaceWith(panel);panel.append(summary,...section.childNodes);panel.querySelector('h2')?.remove();
}
function textHeading(title){const summary=document.createElement('summary');summary.textContent=title;return summary;}
const terminalStatuses=new Set(['COMPLETED','PARTIAL','FAILED','CANCELLED','BUDGET_EXCEEDED']);
const engineName=engine=>engine?'Agent':'未记录';
// Keep protocol values, authorization checks and downloadable evidence intact.
const agentLabel=value=>typeof value==='string'?value.replace(/(?<![a-z0-9])(?:open[-_ ]?code|cline)(?![a-z0-9])/gi,'Agent'):value;
const taskViews={text:'Agent 文本回合',sql:'SQL Studio',python:'Python Studio'};
if(!$('view-text-tasks')){
 const button=$('view-coding-tasks').cloneNode(false);
 button.id='view-text-tasks';button.textContent=taskViews.text;
 $('view-coding-tasks').after(button);
}
const taskKey=row=>row.runId+'\0'+row.taskId;
const newRequestId=()=>Array.from(crypto.getRandomValues(new Uint8Array(16)),byte=>byte.toString(16).padStart(2,'0')).join('');
const canStop=row=>!row.readOnly&&!candidate&&!terminalStatuses.has(row.status)&&!confirmedStops.has(taskKey(row));
const stopPending=row=>row.stopPending===true||row.cancellationRequested===true||['CANCEL_REQUESTED','DEADLINE_EXCEEDED'].includes(row.lastError)||row.executionControl?.stopReason!=null;
const reconciliationPending=row=>row.lastError==='EXECUTION_OUTCOME_UNKNOWN'||row.reasonCode==='EXECUTION_OUTCOME_UNKNOWN'||row.currentAction===nativeStopUnknown;
let visibleRows=[],stopBusy=false,checkingStops=false,listGeneration=0,stopBatch=null,visibleStatus='';
const checkedTasks=new Map(),stopResults=new Map(),confirmedStops=new Map();
const historicalEngines=new Map();
let metricFilter='',detailGeneration=0;
let studio='',legacyStudioCache=null,studioLoading=0;
const studioSource=run=>run?.startsWith('sql-generation-')?'sql':/^python-(studio|context|reuse)-/.test(run)?'python':'';
const studioLabel=run=>studioSource(run)==='sql'?'SQL Studio':run.startsWith('python-reuse-')?'Python Studio · 程序复用':run.startsWith('python-context-')?'Python Studio · 上下文问答':'Python Studio';
function taskPreview(value,limit=48){
 const line=String(value||'').replace(/\s+/gu,' ').trim();
 const chars=Array.from(line.slice(0,limit*2+2));
 return chars.length>limit?chars.slice(0,limit).join('')+'…':line;
}
function inputHeading(root,id,label,original,tag='h1'){
 const full=agentLabel(original||label);
 const preview=taskPreview(label,72);
 const wrap=text('div','','input-heading');
 const heading=text(tag,preview);
 wrap.append(heading);
 if(full.trim()===preview)return wrap;
 const toggle=text('button','','link input-toggle');
 toggle.type='button';
 const body=text('div',full,'input-body');
 wrap.dataset.task=id;
 function expand(open){
  body.hidden=!open;
  toggle.textContent=open?'收起原文':'查看原文';
  toggle.setAttribute('aria-expanded',String(open));
 }
 const previous=root.querySelector('.input-heading');
 expand(previous?.dataset.task===id&&previous?.querySelector('.input-toggle')?.getAttribute('aria-expanded')==='true');
 toggle.onclick=()=>expand(body.hidden);
 wrap.append(toggle,body);
 return wrap;
}
function codingTitle(run,name){
 if(/^Reply to the latest user message using the following ordered messages\./i.test(name))return taskViews.text;
 if(/^Read input\/data\//i.test(name)){
  if(name.includes('interpretation_plan.json'))return '任务意图解析';
  if(name.includes('catalog-manifest.json'))return '资产目录检索';
  return 'Agent 规划回合';
 }
 if(!studioSource(run))return taskTitle(name);
 if(!name||internalTaskTitle.test(name)||/^(Read the authorized |Use the (Java-prefetched )?authorized |Answer the (user|supplied)\b)/.test(name))
  return run.startsWith('sql-')?'SQL 智能助手':run.startsWith('python-reuse-')?'程序复用分析':run.startsWith('python-context-')?'上下文问答':'Python 编程助手';
 return name;
}
let tenantId='',platformPage=1,platformMode=!candidate,platformSelection=null;
const dimensions=['model','runtime','skill'];
if(candidate)$('stop-toolbar').hidden=true;
else {
 const filter=$('filters').elements.status;
 const running=filter.querySelector('option[value="RUNNING"]');
 running.value='ACTIVE';
 running.after(new Option('\u505c\u6b62\u5f85\u786e\u8ba4','STOPPING'));
}
const labels={SEALED_PENDING_VALIDATION:"Native sealed; awaiting acceptance",CREATED:'已创建',RUNNING:'执行中',COMPLETED:'已完成',PARTIAL:'部分成功',FAILED:'失败',CANCELLED:'已停止',BUDGET_EXCEEDED:'失败（超时或资源限制）',TASK_STARTED:'任务开始',MODEL_REQUEST_STARTED:'模型请求',MODEL_REQUEST_COMPLETED:'模型回执',TOOL_STARTED:'工具开始',TOOL_COMPLETED:'工具完成',FILE_CHANGED:'文件修改',COMMAND_STARTED:'命令执行',COMMAND_COMPLETED:'执行回执',ERROR_OCCURRED:'执行失败',REPAIR_ATTEMPTED:'修复证据',ARTIFACT_UPLOADED:'成果上传',DELIVERY_VALIDATED:'技术交付',TASK_COMPLETED:'任务完成',TASK_PARTIAL:'任务部分完成',NATIVE_FAILED:'OpenCode 执行失败',DELIVERY_INCOMPLETE:'OpenCode 已完成 · 交付未完成',PLATFORM_STOPPED:'平台任务中断',TASK_LIMIT:'已达执行限制',TASK_FAILED:'任务失败',TASK_CANCELLED:'任务取消',OBSERVATION:'执行记录'};
function compressionLabel(row){
 if(row.executionStage!=='COMPACTION')return '';
 if(row.type==='MODEL_REQUEST_STARTED')return '正在压缩上下文';
 return row.observedStatus==='SUCCEEDED'?'上下文压缩完成':'上下文压缩未完成';
}
const progressLabels={MODEL_REQUEST_STARTED:'已发出模型请求，等待响应',MODEL_REQUEST_COMPLETED:'已收到模型响应',TOOL_STARTED:'工具执行中',TOOL_COMPLETED:'已收到工具结果',COMMAND_STARTED:'命令执行中',COMMAND_COMPLETED:'已收到命令回执',ARTIFACT_UPLOADED:'已上传产物，等待归档',DELIVERY_VALIDATED:'技术交付完成'};
Object.assign(labels,{PAUSED_BUDGET:'等待授权继续',RECOVERING_MODEL:'正在接续任务',WAITING_MODEL:'等待模型恢复'});
let token=sessionStorage.getItem(storage)||'',page=0,total=0,selected=null,events=new Map(),cursor=0,stream=null,refreshTimer=null,objectUrl=null;
const text=(tag,value,cls)=>{const n=document.createElement(tag);n.textContent=agentLabel(value)??'—';if(cls)n.className=cls;return n;};
const date=value=>{const t=typeof value==='number'?value:Date.parse(value);return Number.isFinite(t)?new Date(t).toLocaleString('zh-CN',{hour12:false}):'—';};
const number=value=>typeof value==='number'&&Number.isFinite(value)?value.toLocaleString('zh-CN'):'—';
const duration=ms=>typeof ms==='number'&&Number.isFinite(ms)?ms>=60000?`${Math.floor(ms/60000)} 分 ${Math.floor(ms%60000/1000)} 秒`:`${(ms/1000).toFixed(1)} 秒`:'未提供';
const latency=ms=>typeof ms==='number'&&ms>=0&&ms<1000?number(Math.round(ms))+' 毫秒':duration(ms);
const elapsed=row=>{const start=Date.parse(row.startedAt||row.createdAt),end=row.endedAt?Date.parse(row.endedAt):Date.now();return Number.isFinite(start)&&Number.isFinite(end)?duration(Math.max(0,end-start)):'—';};
const notice=message=>{$('notice').textContent=agentLabel(message)||'';};
function signOut(message){
 if($('stop-confirm').open)dismissStop();
 feedbackState=undefined;
 studio='';legacyStudioCache=null;platformMode=!candidate;page=0;++listGeneration;
 pageGroup='all';platformPage=1;
 $('page-stats').replaceChildren();$('result-count').textContent='';
 $('platform-task-filter').elements.keyword.value='';
 $('platform-task-page').textContent='';$('rows').replaceChildren();
 schedulerMode=false;
 $('nodes-panel').hidden=true;$('view-scheduler').hidden=true;$('scheduler-count').hidden=true;
 $('nodes').replaceChildren();$('scheduler-summary').replaceChildren();
 diagnosisHistory=null;workbench?.reset();checkedTasks.clear();stopResults.clear();confirmedStops.clear();historicalEngines.clear();stopBatch=null;visibleRows=[];token='';tenantId='';sessionStorage.removeItem(storage);selected=null;closePlatformTask();$('platform-task-rows').replaceChildren();stopStream();setMetric('','');renderOverview();for(const name of dimensions)$('metric-'+name)?.replaceChildren(new Option('全部',''));$('login').hidden=false;$('list').hidden=true;$('detail').hidden=true;$('logout').hidden=true;$('account').textContent='';notice(message);}
async function request(path,{body,raw=false}={}){
 const response=await fetch(path,{method:body===undefined?'GET':'POST',headers:{...(token?{Authorization:'Bearer '+token}:{}),...(body===undefined?{}:{'Content-Type':'application/json'})},body:body===undefined?undefined:JSON.stringify(body),cache:'no-store'});
 if(response.status===401){signOut('登录状态已失效，请重新认证。');throw Error('请重新登录');}
 if(raw){if(!response.ok)throw Error(response.status===403?'无权访问此文件':`读取失败 (${response.status})`);return response;}
 let value;
 try{value=await response.json();}catch{throw Error('接口未返回有效 JSON · HTTP '+response.status);}
 if(!response.ok||value?.code&&value.code!==200)
  throw Object.assign(Error(diagnosticText(value?.message)||'请求失败 (HTTP '+response.status+')'),{httpStatus:response.status,apiCode:value?.code});
 return value?.data??value;
}
async function authenticate(){const user=await request('/api/v1/enterprise/auth/me');tenantId=user.tenantId||'';$('account').textContent=user.displayName||user.username||'已登录';$('login').hidden=true;$('logout').hidden=false;await showList();}
$('login-form').onsubmit=async event=>{event.preventDefault();notice('');const form=event.currentTarget;try{const user=await request('/api/v1/enterprise/auth/login',{body:{username:form.username.value,password:form.password.value}});form.password.value='';if(!user.token)throw Error('Java 服务未返回登录凭据');token=user.token;sessionStorage.setItem(storage,token);await authenticate();}catch(error){notice(error.message);}};
$('logout').onclick=()=>signOut('已退出监控页面。');
const internalTaskTitle=/^(?:Answer the supplied user objective as the configured assistant|Analyze the user's explicitly attached original files as the configured assistant|Analyze the user's objective using the delivered authorized local market snapshots)\./i;
const nativeStopUnknown='Native transport outcome unknown; stop must be reconciled';
const taskTitle=value=>value&& !internalTaskTitle.test(value)?value:'\u5bf9\u8bdd\u4efb\u52a1';
const taskAction=row=>row.currentAction===nativeStopUnknown
 ?(stopPending(row)?'\u505c\u6b62\u8bf7\u6c42\u5df2\u8bb0\u5f55\uff0c\u7b49\u5f85\u6267\u884c\u8282\u70b9\u786e\u8ba4':'\u6267\u884c\u4e2d\u65ad\uff0c\u7b49\u5f85\u8282\u70b9\u786e\u8ba4')
 :({'Native text turn completed':'文本回合已完成','Runtime cancellation requested':'已请求停止任务',
   'Studio source proposals parsed and staged for review':'已生成草稿，等待审核'})[row.currentAction]||row.currentAction;
function badge(value,pending,reconciling,reason){
 if(!terminalStatuses.has(value)&&pending)return text('span','\u505c\u6b62\u5f85\u786e\u8ba4','badge STOPPING');
 if(value==='RUNNING'&&reconciling)return text('span','\u6267\u884c\u5f85\u5bf9\u8d26','badge STOPPING');
 if(value==='BUDGET_EXCEEDED'&&reason==='DEADLINE_EXCEEDED')return text('span','失败（超时）','badge '+value);
 return text('span',labels[value]||value,'badge '+value);
}
function stopStream(){if(stream)stream.abort();stream=null;clearTimeout(refreshTimer);refreshTimer=null;}
async function showList(){diagnosisHistory=null;selected=null;stopStream();closePlatformTask();workbench?.reset();$('detail').hidden=true;$('list').hidden=false;await loadList();}
$('back').onclick=()=>showList().catch(error=>notice(error.message));
$('filters').onsubmit=event=>{event.preventDefault();setMetric('','');resetList();};
$('refresh').onclick=()=>{legacyStudioCache=null;loadList().catch(error=>notice(error.message));};
const taskForm=$('task-submit-form');
if(!candidate)$('new-task').hidden=false;
$('new-task').onclick=async()=>{
 taskForm.reset();
 const submit=taskForm.querySelector('[type=submit]');
 const status=$('task-submit-status');
 const {model,files}=taskForm.elements;
 submit.disabled=true;
 model.replaceChildren();
 files.replaceChildren();
 taskForm.dataset.requestId=newRequestId();
 status.textContent='正在读取模型和授权文件…';
 $('task-submit').showModal();
 try {
  const [models,assets]=await Promise.all([
   request('/api/v1/data-science/python/models'),
   request('/api/v1/data-science/user-assets?limit=100')
  ]);
  for(const entry of models)model.add(new Option(entry.label||entry.value,entry.value,entry.defaultModel,entry.defaultModel));
  for(const file of assets)if(['DOCUMENT','DATASET','ARTIFACT','CONTEXT'].includes(file.kind))
   files.add(new Option(file.fileName,file.id));
  status.textContent=models.length?'':'当前账户没有可用模型。';
  submit.disabled=!models.length;
 }catch(error){status.textContent=agentLabel(error.message);}
};
$('close-task-submit').onclick=()=>$('task-submit').close();
taskForm.onsubmit=async event=>{
 event.preventDefault();
 const {model,files,instruction,delivery}=taskForm.elements;
 const submit=taskForm.querySelector('[type=submit]'),status=$('task-submit-status');
 const fileIds=Array.from(files.selectedOptions,option=>option.value);
 if(fileIds.length>8){status.textContent='最多选择 8 个文件。';return;}
 if(!instruction.value.trim()){status.textContent='请输入任务需求。';return;}
 submit.disabled=true;
 status.textContent='正在提交任务…';
 try {
  const artifactTypes=delivery.value==='ANALYSIS'?['SOURCE','RESULT','CHART']:[delivery.value];
  const task=await request('/api/v1/coding/tasks',{body:{
   requestId:taskForm.dataset.requestId,modelName:model.value,fileIds,instruction:instruction.value.trim(),artifactTypes
  }});
  $('task-submit').close();
  await openTask(task.runId,task.taskId);
 }catch(error){
  if($('task-submit').open)status.textContent=agentLabel(error.message);
  else notice(error.message);
 }finally{submit.disabled=false;}
};
$('previous').onclick=()=>{page=Math.max(0,page-1);checkedTasks.clear();loadList().catch(error=>notice(error.message));};
$('next').onclick=()=>{page++;checkedTasks.clear();loadList().catch(error=>notice(error.message));};
let schedulerRequest,schedulerMode=false;
async function loadNodes(){
 const panel=$('nodes-panel'),session=token;
 const detail=schedulerMode;
 if(!panel||candidate||(schedulerRequest?.session===session&&schedulerRequest.detail===detail))return;
 const current=schedulerRequest={session,detail};
 try{
  const value=await request(root+'/scheduler/nodes');
  if(detail&&value.queues&&current===schedulerRequest&&session===token){
   try{value.workerTasks=await request(root+'/scheduler/workers');}
   catch{value.workerTasks={available:false};}
  }
  if(session!==token||current!==schedulerRequest)return;
  $('view-scheduler').hidden=value.engine!=='temporal';
  if($('view-scheduler').hidden){
   if(schedulerMode)changeTaskView(true);
   return;
  }
  renderScheduler(panel,value);
  if(schedulerMode)markUpdated();
 }catch{
  if(session!==token||current!==schedulerRequest)return;
  $('view-scheduler').hidden=false;
  renderScheduler(panel,{error:true});
  if(schedulerMode)$('updated').textContent='更新失败';
 }finally{if(current===schedulerRequest)schedulerRequest=null;}
}
function networkTable(network,issues){
 const section=document.createElement('section');
 section.append(text('h3','容器网络'));
 if(!network?.containers){
  const message=network?.status==='INVALID'?'网络采样格式异常，请检查采集服务。':'未收到容器网络快照，请检查采集服务和 API 只读挂载。';
  section.append(text('p',message,'muted'));
  const help=document.createElement('details');
  help.append(text('summary','查看现场排查步骤'),
   text('p','在部署主机检查定时器和最近一次采集日志。旧版安装包可能未启用监控服务。'),
   text('pre','systemctl status ros21-network-monitor.timer\njournalctl -u ros21-network-monitor.service -n 20'),
   text('p','确认 API 可只读访问 /run/ros-runtime-switches/network-monitor.json。多项目部署请检查 /etc/ros21/network-monitor.json 的容器清单。'));
  section.append(help);
  issues(message);
  return section;
 }
 const stale=network.status!=='OK';
 if(stale)issues('网络采样已超过 90 秒，以下为历史状态，请检查宿主机采集服务。');
 const states={SHARED:'与 API 共享',ATTACHED:'独立网络',HOST:'宿主机网络',ISOLATED:'网络隔离',UNKNOWN:'状态无法读取',STOPPED:'已停止',MISMATCH:'与 API 网络不一致'};
 const results={OK:'连通',DNS:'解析失败',WRONG_IP:'解析目标不符',TIMEOUT:'连接超时',REFUSED:'拒绝连接',UNREACHABLE:'网络不可达',UNKNOWN:'检测失败',CHANGED:'网络已变更',TARGET_DOWN:'目标未运行'};
 const rows=network.containers.map(n=>({...n,failed:n.checks.filter(c=>c.status!=='OK'),bad:['UNKNOWN','STOPPED','MISMATCH'].includes(n.state)}));
 const abnormal=n=>n.bad||n.failed.length>0;
 rows.sort((a,b)=>Number(abnormal(b))-Number(abnormal(a)));
 const checks=rows.flatMap(n=>n.checks);
 section.append(text('p',new Date(network.sampledAt).toLocaleString()+' · '+rows.length+' 个容器 · '+checks.filter(c=>c.status==='OK').length+' / '+checks.length+' 条链路连通。仅检测配置的网络路径和 TCP 端口，不验证业务登录。','muted'));
 const wrap=text('div','','scheduler-scroll'),table=document.createElement('table');
 table.className='network-grid';
 const head=table.createTHead().insertRow();
 for(const label of ['容器','网络状态','目标与端口'])head.append(text('th',label));
 const body=table.createTBody();
 for(const n of rows){
  const name=n.name.replace(/opencode/ig,'agent');
  const link=c=>c.label+' :'+c.port+' · '+results[c.status];
  if(!stale&&abnormal(n))issues(name+' · '+(n.bad?states[n.state]:n.failed.map(link).join('，')),true);
  const tr=body.insertRow(),identity=tr.insertCell();
  identity.append(text('strong',name),text('small',n.container.replace(/opencode/ig,'agent'),'muted'));
  tr.append(text('td',states[n.state],n.bad?'network-bad':''));
  const cell=tr.insertCell();
  for(const c of [...n.failed,...n.checks.filter(c=>c.status==='OK')])
   cell.append(text('span',link(c),c.status==='OK'?'network-ok':'network-bad'));
  if(!n.checks.length)cell.textContent=n.state==='ISOLATED'?'按配置隔离，未探测':n.bad?'未探测':'未配置出站检测';
 }
 wrap.append(table);section.append(wrap);
 return section;
}
function workerTables(data,queues,label,issues){
 const section=document.createElement('section'),workers=new Map();
 const tasks=data.active||[],now=data.sampledAt||Date.now();
 const ago=t=>t?duration(Math.max(0,now-t))+'前':'—';
 function table(headers,cls){
  const wrap=text('div','','scheduler-scroll'),table=document.createElement('table');
  table.className=cls;
  const head=table.createTHead().insertRow();
  for(const name of headers)head.append(text('th',name));
  wrap.append(table);section.append(wrap);
  return table.createTBody();
 }
 function worker(id){
  if(!workers.has(id))workers.set(id,{queues:new Set(),tasks:[],last:0});
  return workers.get(id);
 }
 for(const q of queues)for(const p of q.workers||[]){
  const w=worker(p.id);w.queues.add(label(q));w.last=Math.max(w.last,p.lastAccess);
 }
 for(const task of tasks)if(task.worker)worker(task.worker).tasks.push(task);
 section.append(text('h3','Worker 节点 · '+workers.size));
 const nodes=table(['Worker 标识','轮询类型','最近轮询','本租户执行中','最近活动心跳'],'worker-grid');
 for(const [id,w] of workers){
  const tr=nodes.insertRow();
  for(const v of [id,[...w.queues].join('、')||'未观测到轮询',ago(w.last),data.available&&!data.partial?w.tasks.length:'—',
    ago(Math.max(0,...w.tasks.map(t=>t.heartbeatAt||0)))])tr.append(text('td',v));
 }
 if(!workers.size)section.append(text('p','暂无 Worker 轮询或活动记录。','muted'));
 section.append(text('p','按 Temporal Worker 身份汇总，多个进程可能共用同一标识。轮询时间与任务心跳分别记录。','muted'));
 if(!data.available)issues('Worker 在途任务暂不可用，请检查 Temporal 查询服务。');
 if(data.partial)issues('本次任务采样不完整，部分任务或心跳可能未显示。');
 section.append(text('h3','Worker 在途任务 · '+(data.available?tasks.length:'—')));
 const phase={SCHEDULED:'等待调度',WORKFLOW:'工作流处理中',STARTED:'执行中',CANCEL_REQUESTED:'取消中',RUNNING:'执行中',DISPATCHED:'已分配',WAITING_MODEL:'等待模型',UNKNOWN:'暂未获取',QUEUED:'排队中'};
 function title(tr,t){
  const name=taskPreview(codingTitle(t.runId,t.name));
  const cell=tr.insertCell(),button=text('button',name||t.taskId,'link');
  button.title=button.textContent;
  button.onclick=()=>openObservation(t).catch(error=>notice(error.message));
  const shortId=t.taskId.length>24?t.taskId.slice(-16):t.taskId;
  cell.append(button,taskIdControl(t.taskId,'ID · '+shortId));
 }
 if(tasks.length){
  const body=table(['任务 / ID','Worker','执行节点','当前阶段','尝试次数','最近心跳','累计用时'],'worker-grid worker-tasks');
  for(const t of tasks){
   const tr=body.insertRow();title(tr,t);
   const last=t.heartbeatAt||t.startedAt;
   const late=t.state==='STARTED'&&last&&now-last>30000;
   if(late)issues((t.worker||'Worker')+' · '+t.taskId+' 超过 30 秒未收到活动心跳。');
   for(const v of [t.worker||'—',t.node||'—',phase[t.phase]||phase[t.state]||t.state,t.attempt,ago(t.heartbeatAt),duration(now-t.createdAt)]){
    const cell=text('td',v);cell.title=cell.textContent;tr.append(cell);
   }
   if(late)tr.cells[5].className='network-bad';
  }
 }else section.append(text('p',data.available?'当前租户暂无匹配的在途分析任务。':'暂时无法获取任务状态。','muted'));
 const recent=data.recent||[];
 if(recent.length){
  const details=document.createElement('details');
  details.open=workerHistoryOpen;
  details.ontoggle=()=>{if(details.isConnected)workerHistoryOpen=details.open;};
  details.append(text('summary','最近结束的分析回合 · '+recent.length));
  section.append(details);
  const body=table(['任务 / ID','结果','结束时间','用时'],'worker-grid worker-tasks worker-history');
  details.append(section.lastChild);
  for(const t of recent){
   const tr=body.insertRow();title(tr,t);
   tr.insertCell().append(badge(t.status));
   tr.append(text('td',date(t.endedAt)),text('td',duration(t.endedAt-t.createdAt)));
  }
 }
 return section;
}
let workerHistoryOpen=false;
function renderScheduler(panel,value){
 const nodes=value.nodes||[],queues=value.queues||[],alerts=[];
 const online=nodes.filter(n=>n.online);
 const box=$('nodes'),summary=$('scheduler-summary');
 const issues=(msg,critical=false)=>alerts.push(text('div',msg,critical?'scheduler-danger':'scheduler-warning'));
 const size=n=>Number.isFinite(n)?(n/1073741824).toFixed(2)+' GiB':'—';
 const total=(items,key)=>items.length&&items.every(x=>Number.isFinite(x[key]))?items.reduce((s,x)=>s+x[key],0):'—';
 const rate=n=>Number.isFinite(n)?n.toFixed(2):'—';
 const label=q=>q.queue.endsWith('.mcp')?(q.type==='workflow'?'MCP 工作流':'MCP 活动'):
  q.type==='workflow'?'工作流':q.queue.endsWith('.control')?'控制活动':'执行活动';
 box.replaceChildren();
 summary.replaceChildren(text('strong',value.queues?'Temporal 调度':'执行节点'));
 if(value.error)issues('调度状态暂不可用，请刷新重试。',true);
 if(value.queues&&!nodes.length)issues('未发现执行节点，请检查节点配置。',true);
 for(const n of nodes){
  const id=n.nodeId.replace(/opencode/ig,'agent')+' · ';
  if(!n.online){
   if(!n.elastic||!online.length)issues(id+'节点无响应，请检查服务和网络。',true);
   continue;
  }
  if(n.draining)issues(id+'正在排空，暂停接收新任务。');
  if(n.pressure==='disk'||n.pressure==='memory'){
   const key=n.pressure,resource=key==='disk'?'磁盘':'内存';
   const detail=n[key+'RequiredBytes']!=null?'，可用 '+size(n[key+'AvailableBytes'])+'，准入要求 '+size(n[key+'RequiredBytes']):'';
   issues(id+resource+'不足'+detail+'。新任务等待分配，请释放'+resource+'。',true);
  }else if(n.pressure)issues(id+'资源检测异常，暂停分配新任务。',true);
  if(n.queued>0)issues(id+n.queued+' 个任务等待分配，最长已等 '+duration(n.oldestWaitMs)+'。');
 }
 for(const q of queues){
  if(q.pollers==null||q.backlog==null)issues(label(q)+'队列指标暂不可用，请检查 Temporal 连接和权限。');
  else if(!q.pollers)issues(label(q)+'队列未检测到轮询器，请检查调度服务。',true);
  else if(q.backlog>0&&q.oldestSeconds>=60)issues(label(q)+'队列积压约 '+q.backlog+' 项，最早已等待 '+duration(q.oldestSeconds*1000)+'。');
 }
 const workerPanel=value.workerTasks?workerTables(value.workerTasks,queues,label,issues):null;
 const network=value.network||value.queues?networkTable(value.network,issues):null;
 const critical=alerts.some(a=>a.className==='scheduler-danger');
 panel.dataset.level=critical?'danger':alerts.length?'warning':'ok';
 if(alerts.length||value.queues)summary.append(text('span',alerts.length?alerts.length+' 条告警':'正常','scheduler-state'));
 if(!value.error){
  summary.append(text('span','在线节点 '+online.length+' / '+nodes.length),
   text('span','在线槽位 '+total(online,'activeWorkers')+' / '+total(online,'maxWorkers')));
  if(value.queues)summary.append(text('span','等待分配 '+total(online,'queued')),text('span','队列积压 '+total(queues,'backlog')));
 }
 const count=$('scheduler-count');
 count.hidden=!alerts.length;
 count.textContent=alerts.length?String(alerts.length):'';
 count.setAttribute('aria-label',alerts.length+' 条告警');
 if(alerts.length){
  const warnings=document.createElement('div');
  warnings.className='scheduler-alerts';
  warnings.setAttribute('role','status');
  warnings.append(...alerts);summary.append(warnings);
 }
 if(value.queues){
  box.append(text('h3','Temporal 队列 · '+value.namespace));
  const wrap=text('div','','scheduler-scroll'),table=document.createElement('table');
  const head=table.createTHead().insertRow();
  for(const title of ['类型','队列名称','轮询器','预计积压','最长等待','入队 / 秒','派发 / 秒'])head.append(text('th',title));
  const body=table.createTBody();
  for(const q of queues){
   const tr=body.insertRow();
   for(const v of [label(q),q.queue,q.pollers,q.backlog,q.backlog?duration(q.oldestSeconds*1000):'—',rate(q.addedPerSecond),rate(q.dispatchedPerSecond)])tr.append(text('td',v));
  }
  wrap.append(table);box.append(wrap,text('p','采样于 '+new Date(value.observedAt).toLocaleTimeString()+'。队列积压按调度任务估算，等待分配按执行节点统计。两者不可相加。','muted'));
 }
 if(workerPanel)box.append(workerPanel);
 if(nodes.length)box.append(text('h3','执行节点'));
 for(const n of nodes)box.append(facts([['节点',(n.aliases||[n.nodeId]).join(' / ').replace(/opencode/ig,'agent')],['状态',!n.online?(n.elastic?'弹性节点未在线':'无响应'):n.draining?'排空中':n.pressure?'暂停分配':'在线'],
  ['已用 / 总槽位',(n.activeWorkers??'—')+' / '+(n.maxWorkers??'—')],['等待分配',n.queued],['最长等待',n.queued?duration(n.oldestWaitMs):'—'],
  ['磁盘可用 / 准入要求',size(n.diskAvailableBytes)+' / '+size(n.diskRequiredBytes)],['内存可用 / 准入要求',size(n.memoryAvailableBytes)+' / '+size(n.memoryRequiredBytes)],
  ['Agent 内存',n.workerMemoryBytes==null?'—':(n.workerMemoryBytes/1048576).toFixed(1)+' MiB'],['Agent CPU 时间',n.workerCpuTimeNanos==null?'—':(n.workerCpuTimeNanos/1e9).toFixed(1)+' s'],
  ['收尾中',n.settling],['网关内存',n.gatewayMemoryBytes==null?'—':(n.gatewayMemoryBytes/1048576).toFixed(1)+' MiB']]));
 if(network)box.append(network);
}
function resetList(){page=0;checkedTasks.clear();loadList().catch(error=>notice(error.message));}
function rangeForCards(){
 const end=new Date(),start=new Date(end);
 start.setHours(0,0,0,0);
 start.setDate(start.getDate()-(Number($('metric-period')?.value||1)-1));
 return {from:start.getTime(),to:end.getTime()};
}
function setMetric(name,label){
 metricFilter=name;
 if($('clear-metric')){
  $('clear-metric').hidden=!name;
  $('clear-metric').textContent=label?label+' ×':'';
 }
}
function rateText(rate){
 return rate?.denominator?new Intl.NumberFormat('zh-CN',{style:'percent',maximumFractionDigits:1})
  .format(rate.numerator/rate.denominator)+' · '+number(rate.numerator)+' / '+number(rate.denominator):'—';
}
function dimensionParams(params){
 for(const name of dimensions){const value=$('metric-'+name)?.value;if(value)params.set(name,value);}
}
function refreshDimension(name,options){
 const select=$('metric-'+name),value=select.value;
 select.replaceChildren(new Option('全部',''));
 for(const entry of new Set([...(options||[]),...(value?[value]:[])])){
  const option=new Option(entry.startsWith('sha256:')?entry.slice(0,19)+'…':entry,entry);
  option.title=entry;select.add(option);
 }
 select.value=value;
}
function renderOverview(data={}){
 const host=$('metric-cards');if(!host)return;
 host.replaceChildren();
 const cards=[
  ['active','当前运行任务',number(data.running),'当前授权范围'],
  ['finished','完成任务',data.completion?.denominator?number(data.completion.denominator):'—',rateText(data.completion)],
  ['requests','模型请求总次数',number(data.requests),'实际网关记录'],
  ['tokens','Token 总消耗',number(data.tokens),data.meteredRequests?number(data.meteredRequests)+' / '+number(data.requests)+' 次有总量回执':'模型用量回执'],
  ['duration','平均任务耗时',data.averageDurationMs==null?'—':duration(data.averageDurationMs),data.durationSamples?number(data.durationSamples)+' 个任务':'实际开始及结束时间'],
  ['tools','工具调用成功率',rateText(data.tools),'成功 / 有结果的调用'],
 ];
 for(const [key,label,value,description] of cards){
  const button=text('button','','metric-card');button.type='button';button.setAttribute('aria-pressed',String(metricFilter===key));
  button.append(text('span',label),text('strong',value),text('small',description,'muted'));
  button.onclick=()=>{const active=metricFilter!==key;setMetric(active?key:'',active?label:'');resetList();};host.append(button);
 }
}
async function loadOverview(generation,accountToken){
 if(candidate||!$('task-metrics'))return;
 const params=new URLSearchParams(rangeForCards());dimensionParams(params);
 try{
  const data=await request(root+'/overview?'+params);
  if(selected||generation!==listGeneration||accountToken!==token)return;
  if(!data||!Object.hasOwn(data,'running'))return;
  refreshDimension('model',data.models);refreshDimension('runtime',data.runtimeVersions);refreshDimension('skill',data.skillVersions);
  renderOverview(data);
 }catch{if(generation===listGeneration&&accountToken===token)renderOverview();}
}
if($('task-metrics')){
 $('task-metrics').hidden=candidate;
 $('metric-period').onchange=resetList;
 for(const name of dimensions)$('metric-'+name).onchange=resetList;
 $('clear-metric').onclick=()=>{setMetric('','');resetList();};
 renderOverview();
}
// Older API builds ignore studio. Page through the same authenticated owner view
// and cache only matching terminal rows while the ordered result set is stable.
async function codingPage(params,generation){
 if(!studio)return request(root+'/tasks?'+params);
 const source=studio,query=new URLSearchParams(params),offset=page*20;
 query.set('studio',source);
 studioLoading=generation;
 try{
  const result=await request(root+'/tasks?'+query);
  if(result.studio===source||generation!==listGeneration)return result;
  query.set('size','100');query.set('page','0');
  const first=await request(root+'/tasks?'+query);
  if(generation!==listGeneration)return result;
  const key=JSON.stringify([query.toString(),first.total,first.items[0]?.runId,first.items[0]?.taskId]);
  if(legacyStudioCache?.key!==key)legacyStudioCache={key,pages:new Map()};
  const cache=legacyStudioCache.pages,items=[];
  for(let i=0;i*100<first.total;i++){
   if(i>0&&cache.has(i)){items.push(...cache.get(i));continue;}
   query.set('page',String(i));
   const batch=i===0?first:await request(root+'/tasks?'+query);
   if(generation!==listGeneration)return result;
   const rows=batch.items.filter(row=>(studioSource(row.runId)||(row.deliveryMode==='TEXT'?'text':''))===source);
   if(batch.items.every(row=>terminalStatuses.has(row.status)))cache.set(i,rows);
   items.push(...rows);
  }
  return {...first,items:items.slice(offset,offset+20),total:items.length};
 }finally{if(studioLoading===generation)studioLoading=0;}
}
async function loadList(){
 if(!token||selected||platformSelection)return;
 $('monitor-task-views').hidden=candidate;
 $('platform-task-list').hidden=!platformMode;
 $('coding-task-list').hidden=platformMode||schedulerMode;
 $('nodes-panel').hidden=!schedulerMode;
 $('view-scheduler').setAttribute('aria-pressed',String(schedulerMode));
 $('new-task').hidden=candidate||schedulerMode;
 $('view-platform-tasks').setAttribute('aria-pressed',String(platformMode));
 $('view-coding-tasks').setAttribute('aria-pressed',String(!platformMode&&!studio&&!schedulerMode));
 for(const source of Object.keys(taskViews))$('view-'+source+'-tasks').setAttribute('aria-pressed',String(studio===source));
 $('task-metrics').hidden=candidate||!!studio;
 if(studio)$('interaction-routing').hidden=true;
 if(!candidate)void loadNodes();
 if(schedulerMode){
  ++listGeneration;
  $('view-summary').textContent='查看调度告警、队列积压和执行节点资源';
  $('updated').textContent='正在更新…';
  return;
 }
 $('view-summary').textContent=studio?taskViews[studio]+' · 查看当前账号的智能助手执行记录、模型用量与工具调用':platformMode?'跟踪平台任务的执行进度与交付结果':'查看执行节点、模型用量与工具调用情况';
 $('updated').textContent='正在更新…';
 if(platformMode)return loadPlatformList();

 const generation=++listGeneration,accountToken=token,filter=$('filters'),params=new URLSearchParams({page:String(page),size:'20',name:filter.elements.namedItem('name').value,status:filter.status.value});
 if(filter.from.value)params.set('from',String(new Date(filter.from.value).getTime()));if(filter.to.value)params.set('to',String(new Date(filter.to.value).getTime()));
 if(!candidate&&!studio){
  dimensionParams(params);
  if(metricFilter){
   if(metricFilter==='active'){params.set('status','ACTIVE');params.delete('from');params.delete('to');}
   else{const range=rangeForCards();params.set('from',range.from);params.set('to',range.to);params.set('status','');params.set('metric',metricFilter);}
  }
  void loadOverview(generation,accountToken);
  void loadInteractionRouting(generation,accountToken).catch(()=>{});
 }
 const result=await codingPage(params,generation).catch(error=>{
  if(generation===listGeneration&&accountToken===token)$('updated').textContent='更新失败';
  throw error;
 });if(selected||generation!==listGeneration||accountToken!==token)return;
 markUpdated();
 total=result.total;visibleStatus=params.get('status');visibleRows=result.items;
 renderListRows();
 notice(result.projectionLagging?'监控查询投影正在补读；执行仍由原任务日志控制。':'');
}
const platformStates={SUBMITTED:'排队中',AUTHORIZING:'权限检查',PLANNING:'规划中',PLAN_VALIDATING:'计划校验',
 WAITING_APPROVAL:'等待确认',EXECUTING:'执行中',EVALUATING:'结果检查',REPAIRING:'修复中',DELIVERING:'交付中',
 SUCCEEDED:'执行已结束',PARTIAL:'部分成功',FAILED:'失败',CANCELLED:'已停止',REJECTED:'已拒绝'};
const platformTerminal=new Set(['SUCCEEDED','PARTIAL','FAILED','CANCELLED','REJECTED']);
const platformModes={CHAT:'普通问答',FILE_ANALYSIS:'附件分析',MCP_ANALYSIS:'业务数据分析',CODING:'独立代码任务'};
const routingReasons={AGENT_MCP_BINDING_REQUIRES_INTERPRETATION:'需要解析助手绑定的业务工具',DIRECT_MODEL:'直接回答',ANSWERED_WITHOUT_TOOLS:'文本即可回答',EXPLICIT_TOOL:'已选择工具',ACCEPTED_PLAN:'已确认计划'};
const platformStatus=task=>platformStates[task.canonicalState]||task.status||'未记录';
function submitterName(task){
 const name=task.submitterName?.trim()||task.submitterUsername?.trim();
 return name&&name!==task.userId&&name!==task.submitterUserId&&!/^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/i.test(name)?name:'未记录';
}
const platformApi='/api/v1/agent/tasks';
const platformEventPage=100;
function platformTaskLink(task){
 const link=text('button',taskPreview(taskTitle(task.question)),'link routing-task-name');
 link.type='button';link.title=link.textContent;
 link.onclick=()=>openPlatformTask(task).catch(error=>notice(error.message));
 return link;
}
function markUpdated(){
 $('updated').textContent='更新于 '+new Date().toLocaleTimeString('zh-CN',{hour12:false});
}
const pageGroups=[
 ['all','本页任务','M4 5h16v14H4z M4 10h16M10 10v9'],
 ['active','进行中','M2 12h5l3-8 4 16 3-8h5'],
 ['success','已完成','M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M8 12l3 3 5-6'],
 ['attention','需关注','M12 3 2 21h20L12 3zM12 9v5m0 3v.2'],
 ['cancelled','已停止','M21 12a9 9 0 1 1-18 0 9 9 0 1 1 18 0M6 6l12 12']
];
function taskGroup(task){
 switch(task.canonicalState){
  case 'SUCCEEDED':return 'success';
  case 'CANCELLED':return 'cancelled';
  case 'FAILED':case 'PARTIAL':case 'REJECTED':case 'WAITING_APPROVAL':return 'attention';
  default:return platformStates[task.canonicalState]?'active':'other';
 }
}
function statusChip(task){
 return text('span',platformStatus(task),'badge state-'+taskGroup(task)+(['FAILED','REJECTED'].includes(task.canonicalState)?' failed':''));
}
function taskIdControl(id,display=id){
 const button=text('button',display,'copy-id');
 button.type='button';button.title='复制任务 ID · '+id;
 button.onclick=async()=>{
  try{await navigator.clipboard.writeText(id);button.textContent='已复制';setTimeout(()=>{button.textContent=display;},1400);}
  catch{button.textContent=id;window.getSelection()?.selectAllChildren(button);notice('已选中任务 ID，请手动复制。');}
 };
 return button;
}
let pageGroup='all';
function renderPlatformRows(result){
 const items=result.items;
 $('page-stats').replaceChildren(...pageGroups.map(([key,label,path])=>{
  const button=text('button','','stat '+key);
  button.type='button';
  button.setAttribute('aria-pressed',String(pageGroup===key));
  if(key==='attention')button.title='等待确认、部分成功、失败或已拒绝';
  const icon=document.createElementNS('http://www.w3.org/2000/svg','svg');
  icon.setAttribute('viewBox','0 0 24 24');icon.setAttribute('aria-hidden','true');
  const shape=document.createElementNS(icon.namespaceURI,'path');shape.setAttribute('d',path);icon.append(shape);
  const count=key==='all'?items.length:items.filter(task=>taskGroup(task)===key).length;
  button.append(icon,text('span',label),text('strong',String(count)));
  button.onclick=()=>{pageGroup=pageGroup===key?'all':key;renderPlatformRows(result);$('page-stats').querySelector('.'+key).focus({preventScroll:true});};
  return button;
 }));
 const rows=items.filter(task=>pageGroup==='all'||pageGroup===taskGroup(task));
 $('result-count').textContent=pageGroup==='all'?'共 '+number(result.total)+' 条':'本页 · '+rows.length+' 条';
 $('platform-task-rows').replaceChildren(...rows.map(task=>{
  const title=document.createElement('td'),state=document.createElement('td'),action=document.createElement('td');
  const link=platformTaskLink(task);
  const detail=text('button','详情','open-task');detail.type='button';detail.onclick=link.onclick;
  action.append(detail);state.append(statusChip(task));title.append(link,taskIdControl(task.taskId));
  const tr=document.createElement('tr');
  const user=text('td',submitterName(task));
  tr.append(title,state,user,text('td',date(task.createTime)),
   text('td',elapsed({createdAt:task.createTime,endedAt:task.finishedAt})),action);
  return tr;
 }));
 $('platform-task-empty').hidden=rows.length>0;
 $('platform-task-empty').textContent=items.length?'本页没有符合此状态的任务，请选择其他状态。':'没有匹配的任务，请调整搜索条件。';
}
async function loadPlatformList(){
 const generation=++listGeneration,account=token;
 const params=new URLSearchParams({tenantId,page:String(platformPage),pageSize:'20',
  keyword:$('platform-task-filter').elements.keyword.value.trim()});
 let result;
 try{result=await request(platformApi+'/page?'+params);}
 catch(error){
  if(generation!==listGeneration||account!==token)return;
  $('updated').textContent='更新失败';throw error;
 }
 if(account!==token||generation!==listGeneration||platformSelection||selected)return;
 markUpdated();renderPlatformRows(result);
 $('platform-task-page').textContent=`第 ${result.page} 页 · 共 ${result.total} 个任务`;
 $('platform-task-previous').disabled=result.page<=1;
 $('platform-task-next').disabled=result.page>=result.totalPages;
 notice('');
}
function changeTaskView(platform,source='',scheduler=false){
 if(studio!==source||platformMode!==platform||schedulerMode!==scheduler){
  schedulerMode=scheduler;
  studio=source;legacyStudioCache=null;page=0;visibleRows=[];total=0;checkedTasks.clear();
  setMetric('','');$('filters').reset();$('rows').replaceChildren();$('page').textContent='';
  $('empty').hidden=true;$('previous').disabled=true;$('next').disabled=true;updateSelection();
 }
 platformMode=platform;notice('');
 loadList().catch(error=>notice(error.message));
}
$('view-platform-tasks').onclick=()=>changeTaskView(true);
$('view-scheduler').onclick=()=>changeTaskView(false,'',true);
$('view-coding-tasks').onclick=()=>changeTaskView(false);
for(const source of Object.keys(taskViews))$('view-'+source+'-tasks').onclick=()=>changeTaskView(false,source);
$('platform-task-filter').onreset=event=>{
 event.preventDefault();
 event.currentTarget.elements.keyword.value='';
 pageGroup='all';platformPage=1;changeTaskView(true);
};
$('platform-task-filter').onsubmit=event=>{
 pageGroup='all';
 event.preventDefault();platformPage=1;changeTaskView(true);
};
$('platform-task-previous').onclick=()=>{pageGroup='all';platformPage=Math.max(1,platformPage-1);changeTaskView(true);};
$('platform-task-next').onclick=()=>{pageGroup='all';platformPage++;changeTaskView(true);};
$('platform-task-back').onclick=()=>showList().catch(error=>notice(error.message));
$('platform-task-more').onclick=()=>refreshPlatformTask(platformSelection).catch(error=>notice(error.message));
function closePlatformTask(){
 if(platformSelection){
  clearTimeout(platformSelection.timer);
  clearTimeout(platformSelection.linkTimer);
 }
 platformSelection=null;
 $('platform-task-detail').hidden=true;
 $('platform-task-overview').replaceChildren();
 $('platform-task-events').replaceChildren();
}
async function openPlatformTask(task){
 closePlatformTask();
 const view={taskId:task.taskId,cursor:0,linkVersion:0};
 platformSelection=view;
 $('list').hidden=true;$('detail').hidden=true;$('platform-task-detail').hidden=false;
 $('platform-task-timeline').open=false;$('platform-task-more').hidden=true;notice('');
 $('platform-task-overview').append(inputHeading($('platform-task-overview'),task.taskId,taskTitle(task.question),task.question),text('p',task.taskId));
 await refreshPlatformTask(view);
}
function platformError(event,payload){
 if(!event.errorCode&&!['ERROR','RUNTIME_FAILED','RUN_FAILED','TASK_FAILED'].includes(event.type))return '';
 return [payload.payload?.errorMessage,payload.errorMessage,event.errorMessage,payload.message]
  .map(diagnosticText).find(Boolean)||'未记录错误详情，请按事件序号查询任务日志。';
}
function platformPayload(event){
 try{return JSON.parse(event.payload)||{};}catch{return {};}
}
async function openObservation(row){
 stopStream();selected=null;workbench?.reset();closePlatformTask();
 const view={observation:true,taskId:row.taskId,runId:row.runId||'',cursor:0};
 platformSelection=view;
 $('list').hidden=true;$('detail').hidden=true;$('platform-task-detail').hidden=false;
 $('platform-task-timeline').open=true;$('platform-task-more').hidden=true;notice('');
 $('platform-task-overview').append(text('p','正在加载执行记录…'));
 await refreshPlatformTask(view);
}
async function refreshObservation(view){
 const params=new URLSearchParams({runId:view.runId,taskId:view.taskId,after:view.cursor});
 const data=await request(root+'/observation?'+params);
 if(view!==platformSelection)return;
 if(data.own)return openTask(data.runId,view.taskId);
 const row=data.summary;
 view.runId=row.runId;
 $('platform-task-overview').replaceChildren(inputHeading($('platform-task-overview'),row.taskId,codingTitle(row.runId,row.name),row.name),text('p','只读监控 · '+row.taskId),
  facts([['提交用户',submitterName(row)],['执行状态',row.status],['创建时间',date(row.createdAt)],
   ['本回合请求',number(row.modelRequests)],['本回合 Token',number(row.tokens)],['工具调用',number(row.observed.toolCalls)]]));
 const metrics=document.createElement('section');
 renderRunMetrics(metrics,row);
 $('platform-task-overview').append(metrics);
 for(const event of data.events){
  view.cursor=event.sequence;
  const label=[event.nativeEventType||event.type,event.tool,event.status].filter(Boolean).join(' · ');
  $('platform-task-events').append(text('li','#'+event.sequence+'  '+date(event.occurredAt)+'  '+label));
 }
 $('platform-task-more').hidden=data.events.length<100;
 if(data.events.length<100&&!terminalStatuses.has(row.status)){
  view.timer=setTimeout(()=>refreshPlatformTask(view).catch(error=>notice(error.message)),5000);
 }
}
const relatedStates=new Map([
 ['COMPLETED',['已完成','success']],['RUNNING',['执行中','active']],['CREATED',['待执行','active']],
 ['FAILED',['异常','failed']],['BUDGET_EXCEEDED',['预算超限','failed']],
 ['PARTIAL',['部分完成','attention']],['CANCELLED',['已取消','cancelled']]
]);
function renderRelatedTasks(view){
 const panel=view.relatedPanel;
 if(!panel)return;
 panel.replaceChildren();
 if(!view.codingTasks?.size)return;
 panel.append(text('h2','关联执行任务'));
 const links=text('div','','related-tasks');
 for(const coding of view.codingTasks.values()){
  const state=view.relatedStatus?.get(coding.taskId);
  const [label,tone]=relatedStates.get(state)||[view.checking?'查询中':'状态未知','cancelled'];
  const link=text('button','','link related-task '+tone);
  link.type='button';
  link.title=label+' · '+coding.taskId;
  link.append(text('span',label,'badge '+(tone==='failed'?'failed':'state-'+tone)),
   text('span','执行详情 · '+coding.taskId.slice(-10)));
  link.onclick=()=>openObservation(coding).catch(error=>notice(error.message));
  links.append(link);
 }
 panel.append(links);
}
async function refreshRelatedTasks(view){
 clearTimeout(view.linkTimer);
 const run=view.attemptId,check=++view.linkVersion;
 const current=()=>platformSelection===view&&view.linkVersion===check;
 if(!run||!current())return;
 view.checking=true;
 if(!view.relatedStatus)renderRelatedTasks(view);
 const statuses=new Map();
 try{
  // The monitor name filter is a substring search. Only bind exact attempt IDs.
  for(let page=0;current();page++){
   const result=await request(root+'/tasks?'+new URLSearchParams({name:run,page,size:100}));
   if(!current())return;
   for(const row of result.items){
    if(row.runId===run&&row.taskId)statuses.set(row.taskId,row.status);
   }
   if(!result.items.length||!result.size||!result.total||(page+1)*result.size>=result.total)break;
  }
 }catch{
  // Keep event links usable when the optional monitor projection is unavailable.
 }
 if(!current())return;
 view.codingTasks??=new Map();
 for(const id of [...statuses.keys()].reverse()){
  if(!view.codingTasks.has(id))view.codingTasks.set(id,{runId:run,taskId:id});
 }
 view.checking=false;
 const changed=!view.relatedStatus||statuses.size!==view.relatedStatus.size||
  [...statuses].some(([id,status])=>view.relatedStatus.get(id)!==status);
 view.relatedStatus=statuses;
 if(changed)renderRelatedTasks(view);
 if(!platformTerminal.has(view.status)||[...statuses.values()].some(s=>s==='CREATED'||s==='RUNNING'))
  view.linkTimer=setTimeout(()=>refreshRelatedTasks(view),5000);
}
async function refreshPlatformTask(view){
 if(!view||view!==platformSelection||view.loading)return;
 view.loading=true;clearTimeout(view.timer);
 try{
  if(view.observation)return await refreshObservation(view);
  const path=platformApi+'/'+encodeURIComponent(view.taskId);
  const task=await request(path+'?'+new URLSearchParams({tenantId}));
  if(platformSelection!==view)return;
  if(view.attemptId!==task.attemptId){
   view.attemptId=task.attemptId;view.routing=null;view.codingTasks?.clear();
   clearTimeout(view.linkTimer);view.linkVersion++;view.relatedStatus=null;view.checking=false;view.rendered=false;
  }
  if(!view.rendered){renderPlatformTask(task,view);view.rendered=true;}
  const rows=await request(path+'/events?'+new URLSearchParams({tenantId,afterSequence:String(view.cursor),limit:String(platformEventPage)}));
  if(platformSelection!==view)return;
  const newRows=[];
  for(const event of rows){
   if(event.sequence<=view.cursor)continue;
   view.cursor=event.sequence;
   const payload=platformPayload(event);
   const trace=payload.payload?.metadata;
   if(!task.attemptId||!event.attemptId||event.attemptId===task.attemptId){
    if(payload.runtimeTaskRouting)view.routing=payload.runtimeTaskRouting;
    else if(payload.taskRoute)view.routing={...view.routing,taskRoute:payload.taskRoute};
    const routingId=payload.runtimeTaskRouting?.routingModelReceipt?.codingTaskId;
    if(routingId){
     view.codingTasks??=new Map();
     view.codingTasks.set(routingId,{taskId:routingId});
    }
    const codingTask=payload.runtimeTaskRouting?.codingTask||(payload.codingRunId
     ?{runId:payload.codingRunId,taskId:payload.codingTaskId}:trace?.codingEventType?trace:null);
    if(codingTask?.runId&&codingTask.taskId){
     view.codingTasks??=new Map();
     view.codingTasks.set(codingTask.taskId,codingTask);
    }
   }
   if(event.type==='ANSWER_DELTA'||payload.phase==='PUBLIC_SUMMARY')continue;
   const kind=trace?.codingEventType||payload.phase||event.type;
   const label=labels[kind]||({QUESTION:'任务提交',ROUTE_SELECTED:'已确定任务类型',COMPLETE:'任务结束',
     ERROR:'执行错误',REQUEST_SENT:'已发送模型请求',GENERATING:'模型正在生成答复'})[kind]||kind;
   const item=text('li',`${date(event.createTime)} · ${label}${event.errorCode?' · '+event.errorCode:''}`);
   const reason=platformError(event,payload);
   if(reason)item.append(text('p','#'+event.sequence+' · '+reason,'failure-reason'));
   newRows.push(item);
  }
  $('platform-task-events').append(...newRows);
  $('platform-task-more').hidden=rows.length<platformEventPage&&view.cursor>=task.lastEventSequence;
  if(rows.length||view.status!==task.canonicalState)renderPlatformTask(task,view);
  view.status=task.canonicalState;
  if(task.attemptId&&!view.checking&&(!view.relatedStatus||platformTerminal.has(view.status)))void refreshRelatedTasks(view);
  if(!platformTerminal.has(task.canonicalState))view.timer=setTimeout(()=>{
   refreshPlatformTask(view).catch(error=>{if(view===platformSelection)notice(error.message);});
  },rows.length===platformEventPage?0:5000);
 }finally{view.loading=false;}
}
function renderPlatformTask(task,view){
 const overview=$('platform-task-overview'),routing=view.routing,route=routing?.taskRoute;
 const receipt=routing?.modelReceipt;
 const values=[
  ['任务 ID',task.taskId],['状态',platformStatus(task)],['提交用户',submitterName(task)],['会话 ID',task.sessionId],
  ['创建时间',date(task.createTime)],['结束时间',date(task.finishedAt)],
  ['总耗时',elapsed({createdAt:task.createTime,endedAt:task.finishedAt})],
  ['任务类型',route?(platformModes[route.type]||route.type):'未记录'],
  ['路由原因',route?(routingReasons[route.reason]||route.reason):'未记录'],
  ['执行方式',routing?.executionEngine==='MODEL_GATEWAY'?'直接调用模型':engineName(routing?.executionEngine)],
  ['实际模型',receipt?.model],['模型请求',number(receipt?.requestCount)],['输入 Token',number(receipt?.usage?.inputTokens)],
  ['输出 Token',number(receipt?.usage?.outputTokens)],['总 Token',number(receipt?.usage?.totalTokens)],
  ['首 Token 耗时',latency(receipt?.firstTokenMs)],['MCP 调用次数',number(routing?.mcpCalls)],
  ['路由耗时',latency(route?.routingMs)],['路由模型请求',number(route?.routingModelRequests)]
 ];
 const heading=text('div','','task-heading');
 heading.append(statusChip(task),inputHeading(overview,task.taskId,taskTitle(task.question),task.question));
 const ids=text('div','','id-line');ids.append(text('span','任务 ID'),taskIdControl(task.taskId));
 overview.replaceChildren(heading,ids);
 const group=(label,fields)=>{
  const recorded=fields.filter(([,value])=>value!=null&&!['','—','未记录','未提供'].includes(value));
  if(recorded.length)overview.append(text('h2',label),facts(recorded));
 };
 group('任务信息',values.slice(2,7));
 group('执行与模型用量',values.slice(7));
 if(task.errorMessage)overview.append(text('h2','异常信息'),text('p',diagnosticText(task.errorMessage),'platform-task-result problem'));
 if(task.answerSummary)overview.append(text('h2','结果摘要'),text('p',task.answerSummary,'platform-task-result'));
 view.relatedPanel=text('div','','related-panel');
 overview.append(view.relatedPanel);
 renderRelatedTasks(view);
}
async function loadInteractionRouting(generation,accountToken){
 const panel=$('interaction-routing'),body=$('interaction-routing-rows');
 const scopesMatch=()=>!selected&&generation===listGeneration&&accountToken===token;
 let result;
 try{result=await request(root+'/interaction-routing?active=true');}
 catch(error){
  if(scopesMatch()){panel.hidden=true;body.replaceChildren();}
  throw error;
 }
 if(!scopesMatch())return;
 const states={SUBMITTED:'排队中',AUTHORIZING:'权限检查',PLANNING:'规划中',PLAN_VALIDATING:'计划校验',
  WAITING_APPROVAL:'等待确认',EXECUTING:'执行中',EVALUATING:'结果检查',REPAIRING:'修复中',DELIVERING:'交付中'};
 const modes={CHAT:'普通问答',FILE_ANALYSIS:'附件分析',MCP_ANALYSIS:'业务数据分析',CODING:'独立代码任务'};
 const reasons={DIRECT_MODEL:'直接回答',ANSWERED_WITHOUT_TOOLS:'文本即可回答',EXPLICIT_TOOL:'已选择工具',ACCEPTED_PLAN:'已确认计划'};
 const rows=Array.isArray(result)?result.filter(row=>Object.hasOwn(states,row.status)).slice(0,8):[];
 panel.hidden=!rows.length;
 body.replaceChildren(...rows.map(row=>{
  const route=row.routing?.taskRoute;
  const title=platformTaskLink(row);
  const cell=document.createElement('td');
  cell.append(title,text('small',row.taskId));
  const state=document.createElement('td');
  state.append(text('span',states[row.status],'badge RUNNING'));
  const tr=document.createElement('tr');
  tr.append(cell,state,
   text('td',route?`${modes[route.type]||route.type} · ${reasons[route.reason]||'本轮需要执行'}`:'等待路由'),
   text('td',route?`${duration(route.routingMs)} / ${number(route.routingModelRequests)}`:'—'));
  return tr;
 }));
}
function renderListRows(){
 const rows=visibleRows.map(row=>{
  const key=taskKey(row),confirmed=confirmedStops.get(key);
  if(confirmed)return {...row,...confirmed};
  if(!terminalStatuses.has(row.status)&&stopBatch?.get(key)?.state==='pending')return {...row,stopPending:true};
  return row;
 })
  .filter(row=>!['ACTIVE','STOPPING'].includes(visibleStatus)||row.readOnly||canStop(row));
 for(const key of checkedTasks.keys())if(!rows.some(row=>taskKey(row)===key&&canStop(row)))checkedTasks.delete(key);
 $('rows').replaceChildren();
 for(const row of rows)observeStop(row,row.status);
 renderStopBatch();
 const unreadEngines=[];
 for(const row of rows){const tr=document.createElement('tr'),title=document.createElement('td'),link=text('button',taskPreview(codingTitle(row.runId,row.name)),'link');link.title=link.textContent;link.onclick=()=>(row.readOnly?openObservation(row):openTask(row.runId,row.taskId)).catch(error=>notice(error.message));if(studioSource(row.runId))title.append(text('small',studioLabel(row.runId),'row-metrics'));title.append(link,taskIdControl(row.taskId));const select=document.createElement('td'),checkbox=document.createElement('input');checkbox.type='checkbox';checkbox.disabled=!canStop(row)||stopBusy;checkbox.checked=checkedTasks.has(taskKey(row));checkbox.setAttribute('aria-label','\u9009\u62e9\u4efb\u52a1 '+row.taskId);checkbox.onchange=()=>{if(checkbox.checked)checkedTasks.set(taskKey(row),row);else checkedTasks.delete(taskKey(row));updateSelection();};select.append(checkbox);tr.append(select,title);
  if(!candidate){
   const observed=row.observed||{};
   if(observed.models?.length)title.append(text('small',observed.models.join('、'),'row-metrics'));
   title.append(text('small','工具 '+number(observed.toolCalls)+' · Python '+number(observed.pythonExecutions)+'','row-metrics'));
  }
  const m=row.runMetrics;
  if(m?.count>1)title.append(text('small','整次运行 · '+m.count+' 回合 · '+number(m.requests)+' 次请求 · '+runTokens(m)+' Token · '+runElapsed(m),'row-metrics'));
  const submitter=text('td',submitterName(row));
  const engine=text('td',!row.engineType&&!row.readOnly&&!candidate?'读取中':engineName(row.engineType),'engine-cell');
  if(!row.engineType&&!row.readOnly&&!candidate)unreadEngines.push({row,engine});
  tr.append(submitter,engine);
  const times=document.createElement('td');times.append(text('span',date(row.createdAt)),text('small','开始 '+date(row.startedAt)));tr.append(times);
  const state=document.createElement('td');state.append(badge(row.modelRecoveryState||monitorState(row,row.status,row.nativeExecutionStatus),stopPending(row),reconciliationPending(row),row.lastError));
  if(!row.failureSummary&&taskAction(row)){
   const action=text('small',taskAction(row),'action-preview');action.title=action.textContent;state.append(action);
  }
  const failure=document.createElement('td');
  if(row.failureSummary||row.lastError){
   const note=text('span',row.failureSummary||(row.lastError==='CANCEL_REQUESTED'?'已请求停止任务':row.lastError),'action-preview');
   note.title=agentLabel(row.lastError)||note.textContent;failure.append(note);
  }else failure.append(text('span','—','muted'));
  tr.append(state,failure,text('td',number(row.modelRequests)),text('td',row.tokens==null&&row.confirmedTokenLowerBound>0?'≥ '+number(row.confirmedTokenLowerBound):number(row.tokens)),text('td',elapsed(row)));const controls=document.createElement('td');if(row.readOnly){
   const inspect=text('button','只读详情','link');
   inspect.onclick=link.onclick;
   controls.append(inspect);
  }
  if(canStop(row)){const button=text('button',stopPending(row)?'\u91cd\u8bd5\u505c\u6b62':'\u505c\u6b62','danger stop-task');button.disabled=stopBusy;button.onclick=()=>stopTasks([row]);controls.append(button);}if(stopResults.has(taskKey(row)))controls.append(text('small',stopResults.get(taskKey(row))));tr.append(controls);$('rows').append(tr);}updateSelection();
 $('empty').hidden=rows.length>0;$('page').textContent=`第 ${page+1} 页 · 共 ${total} 个任务`;$('previous').disabled=page===0;$('next').disabled=(page+1)*20>=total;
 if(unreadEngines.length)void readHistoricalEngines(unreadEngines);
}
async function readHistoricalEngines(entries){
 const account=token,viewport=entries[0]?.engine;
 for(let i=0;i<entries.length&&token===account&&!selected&&viewport?.isConnected;i+=4){
  await Promise.allSettled(entries.slice(i,i+4).map(async({row,engine})=>{
   const key=taskKey(row);
   if(!historicalEngines.has(key)){
    const lookup=request(root+'/tasks/'+encodeURIComponent(row.runId)+'/'+encodeURIComponent(row.taskId)).then(detail=>detail.engineType);
    historicalEngines.set(key,lookup);
    lookup.catch(()=>{if(historicalEngines.get(key)===lookup)historicalEngines.delete(key);});
   }
   const result=await historicalEngines.get(key).catch(()=>null);
   if(token===account&&engine.isConnected)engine.textContent=engineName(result);
  }));
 }
}
function route(suffix=''){return root+'/tasks/'+encodeURIComponent(selected.runId)+'/'+encodeURIComponent(selected.taskId)+suffix;}
function runTokens(metrics){
 return (metrics.complete?'':'≥ ')+number(metrics.tokens);
}
function runElapsed(metrics){
 return duration(Math.max(0,(metrics.end??Date.now())-metrics.start));
}
function renderRunMetrics(panel,row){
 const m=row.runMetrics;
 panel.replaceChildren(text('h2','整次运行 · 执行指标'));
 if(!m?.turns){
  panel.append(text('p','暂无运行汇总，等待监控记录同步。','muted'));
  return;
 }
 const t=m.tools||{};
 panel.append(facts([['回合数',number(m.count)],['模型请求',number(m.requests)],['Token 消耗',runTokens(m)],
  [m.end==null?'运行中':'运行耗时',runElapsed(m)],['工具失败',number(t.failed||0)]]));
 const sqlCount=n=>!t.sqlComputed&&!t.sqlReused&&t.sqlUnknown?'未记录':(t.sqlUnknown?'≥ ':'')+number(n||0);
 panel.append(text('h3','计算与上下文'),facts([
  ['SQL 实际计算',sqlCount(t.sqlComputed)],['重复请求复用',sqlCount(t.sqlReused)],
  ['输入 Token',t.inputReceipts?((t.inputReceipts<m.requests?'≥ ':'')+number(t.inputTokens)):'未记录'],
  ['输出 Token',t.outputReceipts?((t.outputReceipts<m.requests?'≥ ':'')+number(t.outputTokens)):'未记录'],
  ['输入计量回执',number(t.inputReceipts||0)+' / '+number(m.requests)]]),
  text('p','仅统计查询和探索工具成功返回的计算。重复请求复用指核验后直接返回已有结果，不推断复核意图。≥ 表示记录不完整。','muted'));
 panel.append(text('h3','重复调用分析'),facts([
  ['疑似重复周期',number(t.repeatCycles||0)],['周期内工具调用',number(t.cycleCalls||0)],
  ['重复区间耗时',t.repeatCycles?duration(t.cycleMs):'—'],['区间 Token',t.cycleTokens==null?'—':number(t.cycleTokens)]]),
  text('p','按同一会话内连续重复的工具序列统计，SQL 仅计复用命中。历史记录缺少参数摘要时按交付目标匹配。区间用量按原生完成时间汇总，含缓存输入，不能直接视为可节省量。','muted'));
 const ratio=(n,total)=>total?((n||0)*100/total).toFixed(1)+'%（'+number(n||0)+' / '+number(total)+'）':'—';
 const knownDocs=(t.docHits||0)+(t.docMisses||0);
 panel.append(text('h3','文档与异常修复'),facts([
  ['文档命中率',ratio(t.docHits,knownDocs)],['查询次数',number(t.docCalls||0)],
  ['失败 / 未知',number(t.docErrors||0)+' / '+number(t.docUnknown||0)],
  ['同目标重试成功率',ratio(t.repairSucceeded,t.repairAttempts)],
  ['重复失败',number(t.repeatFailures||0)],['多图报告生成',number(t.reportsBuilt||0)]]),
  text('p','命中率按可判定的文档查询统计，含缓存命中，拼写建议不算命中。修复按同一回合、同一工具和可识别目标在失败后的重试计量；相邻重试错误摘要相同计为重复失败。并发调用不算重试。Token 为整次运行用量。','muted'));
 const readers=[['内存 Arrow','arrowInputs'],['Excel 流式','excelStreams'],['文本分批','textStreams'],
  ['Parquet 扫描','parquetScans'],['兼容读取','compatInputs']];
 const reads=readers.reduce((n,[,key])=>n+(t[key]||0),0);
 if(reads)panel.append(text('h3','自适应数据读取'),facts([
  ...readers.map(([label,key])=>[label,number(t[key]||0)]),
  ['缓存命中 / 输入',number(t.cachedInputs||0)+' / '+number(reads)]]),
  text('p','按成功 SQL 计算回执中的输入表计数。缓存命中包含已注册的计算表。直接复用查询结果时不重复计入。','muted'));
 panel.append(text('h3','文件与工具调用'),facts([
  ['文件 SDK（MCP）',number(t.runtime_python_files||0)],['Python 执行',number(t.runtime_python_execute||0)],
  ['目录探索 glob',number(t.glob||0)],['文件读取 read',number(t.read||0)],
  ['重复读取结果',t.hashedReads?number(t.repeatOutput||0)+' / '+number(t.hashedReads):'—'],
  ['文件写入 write',number(t.write||0)],['编辑及补丁',number((t.edit||0)+(t.apply_patch||0))],
  ['Shell',number(t.shell||0)],['其他工具',number(t.other||0)]]));
 const exposure=t.queryObserved?number(t.queryVisible||0)+' / '+number(t.queryObserved):'未记录';
 const outcome=t.queryCalls?'调用 '+number(t.queryCalls)+' 次，失败 '+number(t.queryErrors||0)+' 次'
   :t.queryVisible?'工具可见，未观察到调用，模型选择原因未知'
   :t.queryObserved?'已记录的工具清单中未出现':'未记录工具清单，无法判断是否可见';
 const staged=n=>n==null?'未记录':number(n);
 panel.append(text('p','业务 Skill 已注册（单回合最多） '+staged(t.businessSkillsStaged)+' · MCP 读取（单回合最多） '+staged(t.mcpSkillReads)+' · 结构化配置 '+staged(t.analysisConfigsStaged)+' · 原生 skill 工具成功加载 '+number(t.skillLoaded||0)+' 次。分发不代表模型已阅读，直接读文件不计入加载次数。','muted'));
 for(const [key,name,hint] of [
   ['analysisRunGuide','结构化分析 analysis_run_guide',t.analysisConfigsStaged===0?'未记录随 Skill 分发的 analysis.json，可检查附件配置和绑定':'请检查配置校验结果及分析工具授权'],
   ['frontendReport','报告装配 frontend_generate_report',t.nonInteractiveRequests?'存在未指定 HTML_JS 的请求，请核对报告模式':'请核对报告模式和工具授权']]){
   const seen=t[key+'Observed'],visible=t[key+'Visible']||0,used=t[key+'Used']||0;
   const reason=used?'':!seen?'工具清单未记录':visible?'可见但未观察到成功调用，选择原因未知':'清单未出现该工具，'+hint;
   panel.append(text('p',name+' · 可见请求 / 已记录清单的请求 '+(seen?number(visible)+' / '+number(seen):'未记录')+' · 成功调用 '+number(used)+' 次 '+reason,'muted'));
 }
 panel.append(text('p','结构化查询 analysis_query · 可见请求 / 已记录清单的请求 '+exposure+' · '+outcome,'muted'));
 panel.append(text('p','文件 SDK 统计通用文件、Excel 和结构化分析工具，不含脚本内调用或独立 Skill。工具按已返回的调用统计，含失败。重复读取结果按 read 回执摘要相同的次数统计，分母为有摘要的成功读取。相同内容可能来自不同文件。','muted'));
 panel.append(text('h3','各回合明细'));
 const wrap=text('div','','table-wrap');
 const table=document.createElement('table');
 table.setAttribute('aria-label','各回合明细');
 const header=table.createTHead().insertRow();
 for(const title of ['回合','状态','创建时间','模型请求','Token','耗时','操作']){
  const th=text('th',title);
  th.scope='col';
  header.append(th);
 }
 const body=table.createTBody();
 for(const turn of m.turns){
  const label=turn.deliveryMode==='TEXT'?'文本回合':'执行回合';
  const tr=body.insertRow();
  const name=text('td',label);
  name.title=turn.taskId;
  tr.append(name,text('td',labels[turn.status]||turn.status),text('td',date(turn.created)),
   text('td',number(turn.modelRequests)),text('td',turn.tokens==null?'≥ '+number(turn.confirmedTokenLowerBound):number(turn.tokens)),
   text('td',duration(turn.durationMs)));
  const action=tr.insertCell();
  if(turn.taskId===row.taskId){
   action.append(text('span','当前回合','muted'));
  }else{
   const button=text('button','查看详情','link');
   button.setAttribute('aria-label','查看'+label+'详情 · '+turn.taskId.slice(-10));
   button.onclick=()=>openObservation({runId:row.runId,taskId:turn.taskId}).catch(error=>notice(error.message));
   action.append(button);
  }
 }
 wrap.append(table);
 panel.append(wrap);
 panel.append(text('p','按同一提交人、同一 Run ID 汇总全部回合。运行耗时包含回合间隔，不含平台前后处理。≥ 表示计量尚不完整。','muted'));
}
const detailTabs=['process','run','model','diagnosis','workbench'];
if(candidate&&$('tab-run'))$('tab-run').hidden=true;
// Owner-scoped archival lookup. Keep only the current task, batch visible failures,
// and defer successful tool payloads until the operator opens their details.
// A compact reading aid for redacted SQL. Never execute it or infer a business intent.
function queryCaption(args,receipt){
 const sql=args.sql?.replace(/\s+/g,' ').trim();
 if(!sql)return '';
 const clip=(s,n)=>s?.length>n?s.slice(0,n)+'\u2026':s;
 const tables=[...new Set(Array.from(sql.matchAll(/\b(?:from|join)\s+("[^"]+"|[\w.$\u0080-\uffff]+)/gi),x=>x[1]))];
 const fields=/\bselect\s+(.+?)\s+from\b/i.exec(sql)?.[1];
 const condition=/\bwhere\s+(.+?)(?=\s+(?:group by|order by|limit|offset|union|having)\b|$)/i.exec(sql)?.[1];
 const window=sql.match(/\b(?:offset|limit)\s+\d+/gi);
 const purpose=args.title|| (window?'\u5206\u9875\u8bfb\u53d6':/\bgroup by\b/i.test(sql)?'\u5206\u7ec4\u6c47\u603b':
   /\b(count|sum|avg|min|max)\s*\(/i.test(sql)?'\u7edf\u8ba1\u6c47\u603b':/\bjoin\b/i.test(sql)?'\u5173\u8054\u67e5\u8be2':condition?'\u7b5b\u9009\u660e\u7ec6':'\u8bfb\u53d6\u660e\u7ec6');
 return [clip(purpose,48),tables.length?'\u8868 '+clip(tables.join('\u3001'),64):null,
   fields?'\u5b57\u6bb5 '+clip(fields,88):clip(sql,88),condition?'\u6761\u4ef6 '+clip(condition,72):null,window?.join(' '),
   receipt.rows!=null?'\u7ed3\u679c '+receipt.rows+' \u884c':receipt.previewRows!=null?'\u9884\u89c8 '+receipt.previewRows+' \u884c':'\u884c\u6570\u672a\u8bb0\u5f55',
   receipt.previewComplete===false?'\u9884\u89c8\u4e0d\u5b8c\u6574':null,receipt.pagination?'\u5173\u8054\u5206\u9875':null].filter(Boolean).join(' \u00b7 ');
}
let feedbackState;
function toolFeedback(host,start,end,{failure=false,receiptTitle,prefetch=false}={}){
 const last=end||start;
 if(candidate||!selected||selected.readOnly||!last?.toolCallId||!last.tool)return;
 const generation=detailGeneration;
 if(feedbackState?.generation!==generation)feedbackState={generation,cache:new Map(),pending:new Map()};
 const state=feedbackState;
 const rows=[start,end].filter((row,i,a)=>row&&a.indexOf(row)===i&&row.detailAssetId&&Number.isSafeInteger(row.sequence));
 const requestPath=route('/tool-feedback');
 async function flush(){
  state.queued=false;
  if(!selected||generation!==detailGeneration||state.busy)return;
  state.busy=true;
  while(state.pending.size&&selected&&generation===detailGeneration){
   const batch=[...state.pending].slice(0,16);
   for(const [seq] of batch)state.pending.delete(seq);
   let values;
   try{values=await request(requestPath+'?sequences='+batch.map(([seq])=>seq).join(','));}catch{}
   for(const [seq,resolve] of batch){
    if(!values)state.cache.delete(seq);
    resolve(values?values[seq]??{}:null);
   }
  }
  state.busy=false;
 }
 function lookup(row){
  if(!state.cache.has(row.sequence)){
   state.cache.set(row.sequence,new Promise(resolve=>state.pending.set(row.sequence,resolve)));
   if(!state.queued){state.queued=true;queueMicrotask(flush);}
  }
  return state.cache.get(row.sequence);
 }
 const panel=document.createElement('div');panel.className='tool-feedback';
 host.append(panel);
 let requested=false;
 async function show(){
  if(requested||!selected||generation!==detailGeneration)return;
  requested=true;
  panel.replaceChildren(text('small','正在读取工具回执…','muted'));
  const data=await Promise.all(rows.map(lookup));
  if(generation!==detailGeneration||!selected)return;
  panel.replaceChildren();
  if(data.includes(null)){
   const retry=text('button','重新读取工具回执');
   retry.onclick=()=>{requested=false;show();};
   panel.append(retry);
  }
  const args={...data[rows.indexOf(start)]},receipt={...data[rows.indexOf(end)]};
  if(last.tool==='shell'){
   const facts=shellEvidence(data[rows.indexOf(start)]?start:null,data[rows.indexOf(end)]?end:null);
   if(facts.program)args.command=facts.program+' …（仅显示程序名）';
   if(facts.maxTimeSeconds!=null)args['curl 请求超时（秒）']=facts.maxTimeSeconds;
   if(args.timeout==='[已隐藏]')args.timeout='旧版接口未提供工具超时值';
   if(facts.detail){
    receipt.detail??=facts.detail+(facts.line?' · 第 '+facts.line+' 行':'');
    if(facts.curlCode!=null){
     receipt.code??='curl 退出码 '+facts.curlCode;
     receipt.curlCode=facts.curlCode;
     // Only a standalone DNS hostname from the scoped workbench, never URL parameters.
     const hostName=String(end.workbench?.stderr||'').match(/^curl: \(6\) Could not resolve host: ([a-z0-9.-]{1,253})\r?$/im);
     if(facts.curlCode===6&&hostName)receipt['解析失败的主机']=hostName[1];
    }
   }
   if(facts.exitCode!=null)receipt.exitCode??=facts.exitCode;
  }
  const reason=receipt.detail||receipt.error||receipt.message;
  const failed=end?.nativeEventType==='tool.failed'||receipt.resultError||failure;
  const diagnosticCode=receipt.code||(receipt.fallbackCode?receipt.fallbackCode+'（上游未提供错误码）':'');
  if(receipt.resultError)panel.append(text('strong','工具调用已返回，业务结果异常','error'));
  if(failed&&host.dataset.call){
   const title=host.querySelector('summary');
   if(title&&!title.querySelector('.tool-error-code'))title.append(text('strong',
    ' · '+(receipt.resultError?'业务异常 · ':'')+(diagnosticCode||'错误详情不可用'),'error tool-error-code'));
  }
  if(last.tool==='execute'){
   const inner=args.requestedTool;
   const count=args.returnsRowCount&&receipt.scalar!=null;
   if(receiptTitle&&inner){
    const snippet=queryCaption(args,receipt);
    receiptTitle.textContent=[inner.replace('runtime_python_',''),count?'仅返回行数 '+receipt.scalar:null,
      snippet].filter(Boolean).join(' · ');
   }
   if(count)panel.append(text('p','代码只返回了 rows（'+receipt.scalar+' 行）。该次回执未包含数据预览、结果表引用和工具建议。','tool-reason'));
  }
  if(receiptTitle&&last.tool==='runtime_python_analysis_query'){
   let feedback=receipt.reuseFeedback;
   let cycles=feedback?.cycle?.cycles;
   if(typeof feedback==='string'){
    // Archived redaction can invalidate JSON after the structured cycle header.
    try{cycles=JSON.parse(feedback)?.cycle?.cycles;}
    catch{cycles=/^\{"cycle":\{"period":\d+,"cycles":(\d+),/.exec(feedback)?.[1];}
   }
   receiptTitle.textContent=['SQL',receipt.computation==='reused'?'\u590d\u7528':receipt.computation==='computed'?'\u8ba1\u7b97':null,
    cycles?'\u5faa\u73af '+cycles+' \u8f6e':null,
    queryCaption(args,receipt)].filter(Boolean).join(' \u00b7 ');
   if(cycles)receiptTitle.className='error';
  }
  const lines=String(reason||'').split(/\r?\n/);
  const brief=lines[0].startsWith('Invalid arguments for tool ')?lines.slice(1).find(line=>line.startsWith('- '))||lines[0]:lines[0];
  const missing=brief?.match(/Referenced (column|table) "([^"]+)" not found/i);
  const syntax=brief?.match(/syntax error at or near "([^"]+)"/i);
  const explanation=/sections: Expected array/.test(brief)?'\u7ae0\u8282\u53c2\u6570 sections \u5e94\u4e3a JSON \u6570\u7ec4\uff0c\u8bf7\u68c0\u67e5\u6b63\u6587\u5f15\u53f7\u8f6c\u4e49\u548c\u6570\u7ec4\u683c\u5f0f':
    missing?.[2]?.toLowerCase()==='rowid'?'\u672a\u627e\u5230 rowid\u3002\u8bf7\u6309\u5df2\u6838\u5b9e\u7684\u6392\u5e8f\u5b57\u6bb5\u786e\u5b9a\u5148\u540e\u987a\u5e8f':
    /Unknown Report theme/.test(brief)?'ValueError \u00b7 \u62a5\u544a\u4e3b\u9898\u4e0d\u652f\u6301\uff0c\u8bf7\u4f7f\u7528 financial':
    /Cannot sum text/.test(brief)?'InvalidOperationError \u00b7 \u6587\u672c\u5217\u65e0\u6cd5\u76f4\u63a5\u6c42\u548c\uff0c\u8bf7\u5148\u6838\u5b9e\u5e76\u8f6c\u6362\u6570\u503c\u7c7b\u578b':
    /Tuple indexed by name/.test(brief)?'TypeError \u00b7 \u5143\u7ec4\u4e0d\u80fd\u6309\u5b57\u6bb5\u540d\u8bfb\u53d6\uff0c\u8bf7\u4f7f\u7528\u4f4d\u7f6e\u7d22\u5f15\u6216\u547d\u540d\u884c':
    missing?'未找到'+(missing[1].toLowerCase()==='column'?'字段':'表或别名')+'“'+missing[2]+'”':
    syntax?'“'+syntax[1]+'”附近有 SQL 语法错误':
    /must appear in the GROUP BY/i.test(brief||'')?'非聚合字段未出现在 GROUP BY 中':
    /use a registered resultTable/i.test(brief||'')?'请使用已登记的结果表引用':brief;
  const summary=[diagnosticCode,explanation].filter(Boolean).join(' · ');
  if(summary)panel.append(text('p',summary.slice(0,320),failed?'error tool-reason':'tool-status'));
  else if(failed&&!data.includes(null))panel.append(text('small','失败事件无可读取的错误详情或错误码。','muted'));
  const detail=failure?document.createElement('details'):panel;
  if(failure){
   detail.dataset.errorKey='tool-'+last.sequence;
   detail.append(textHeading('查看输入与错误详情'));
   detail.open=host.dataset.feedbackOpen==='true';
   panel.append(detail);
  }
  const format=value=>{
   if(typeof value==='string')try{return JSON.stringify(JSON.parse(value),null,2);}catch{return value;}
   return JSON.stringify(value,null,2);
  };
  function block(label,body){
   if(!body)return;
   const pre=document.createElement('pre');pre.textContent=body;
   detail.append(text('strong',label),pre);
  }
  const {sql,requestedTool,returnsRowCount,...parameters}=args;
  if(requestedTool)block('代码中请求的工具',requestedTool);
  if(sql){
   block('执行 SQL',sql);
   const copy=text('button','复制 SQL');
   copy.type='button';
   copy.onclick=async()=>{
    try{await navigator.clipboard.writeText(sql);copy.textContent='已复制';}
    catch{copy.textContent='请选中 SQL 手动复制';}
   };
   detail.lastElementChild.previousElementSibling.append(' ',copy);
  }
  if(Object.keys(parameters).length){
   const formatted=Object.entries(parameters).map(([key,value])=>key+'  '+format(value)).join('\n');
   block('调用参数（已脱敏）',formatted);
  }else if(!sql)detail.append(text('small',!start?'未加载对应的开始事件':!start.detailAssetId?'开始事件没有参数归档':'无可展示的参数，可能为空、已隐藏或归档不可用','muted'));
  if(!end)detail.append(text('small','未收到执行结果，无法判断成败。','muted'));
  if(reason)block(failed?'错误详情':'返回说明',[...new Set([reason,receipt.error,receipt.message].filter(Boolean))].join('\n'));
  else if(failed&&diagnosticCode)detail.append(text('small','归档中只有错误码，未提供具体原因。','muted'));
  const {detail:message,error,message:msg,code,fallbackCode,resultError,recovery,reference,docs,...other}=receipt;
  if(last.tool==='execute'&&'scalar' in other){
   if(returnsRowCount)other.rows=other.scalar;
   delete other.scalar;
  }
  const status=[({SUCCEEDED:'成功',FAILED:'失败',succeeded:'成功',failed:'失败'})[other.status]||other.status,other.computation==='reused'?'复用已有结果':other.computation==='computed'?'实际计算':'',
    other.rows!=null?other.rows+' 行':'',other.durationMs!=null?'SDK '+other.durationMs+' ms':'',other.resultTable].filter(Boolean);
  if(status.length)detail.append(text('p',status.join(' · '),'tool-status'));
  for(const key of ['status','rows','durationMs','resultTable','computation'])delete other[key];
  for(const [key,label] of [['fields','返回字段'],['tables','数据表'],['evidence','证据核对'],['reuseFeedback','结果复用'],['evidenceNote','证据提示']]){
   if(other[key]!=null){block(label,format(other[key]));delete other[key];}
  }
  if(recovery)block('工具建议的修复方式',format(recovery));
  if(reference||docs)block('排错参考',[reference,docs].filter(Boolean).map(format).join('\n'));
  const labels={resultFormat:'结果格式',previewComplete:'预览完整',path:'文件路径',sha256:'SHA-256',source:'来源',
   chartTypes:'图表类型',charts:'图表数',sections:'章节数',validation:'验收状态',next:'下一步建议',reuseSource:'复用来源'};
  if(last.tool==='shell')Object.assign(labels,{exitCode:'Shell 退出码',curlCode:'curl 退出码'});
  if(Object.keys(other).length)block('回执摘要',Object.entries(other).map(([key,value])=>(labels[key]||key)+'  '+format(value)).join('\n'));
  else if(last.tool==='execute'&&end&&!Object.keys(receipt).length&&!data.includes(null))detail.append(text('small','此处不展示原始输出，回执大小 '+(end.resultBytes??'未知')+' B。','muted'));
  else if(end&&!Object.keys(receipt).length&&!data.includes(null))detail.append(text('small','未找到可展示的归档回执。','muted'));
  const session=last.nativeSessionId||last.workbench?.nativeSessionId||last.sessionId;
  detail.append(text('small',['调用 ID · '+last.toolCallId,session&&'会话 '+session,
    start&&'开始 #'+start.sequence,end&&'结束 #'+end.sequence].filter(Boolean).join(' · '),'muted'));
 }
 if(failure)void show();
 else{
  const parent=host.closest('details')||host;
  if(parent.tagName==='DETAILS'){
   parent.addEventListener('toggle',()=>{if(parent.open)void show();});
   if(parent.open||prefetch)void show();
  }else{
   const toggle=document.createElement('details');
   toggle.append(textHeading('查看调用参数与工具回执'),panel);
   host.append(toggle);
   toggle.addEventListener('toggle',()=>{if(toggle.open)void show();});
  }
 }
}

const workbench=window.createAgentWorkbench?.({
 failureReason:row=>eventFailureReason(row,selected),
 toolFeedback,
 request,route,notice,agentLabel,inputHeading,loadOlder:()=> $('history').click(),download:downloadFile
});
function selectDetailTab(name,focus=false){
 workbench?.visible(name==='workbench');
 if((name==='diagnosis'||name==='workbench')&&selected?.outcome)void loadDiagnosisHistory();
 for(const tab of detailTabs){
  const button=$('tab-'+tab),pane=$('pane-'+tab);if(!button||!pane)continue;
  const active=tab===name;button.setAttribute('aria-selected',String(active));button.tabIndex=active?0:-1;pane.hidden=!active;
  if(active&&focus)button.focus();
 }
 if(name==='diagnosis'&&selected?.outcome)renderRepairs();
}
detailTabs.forEach((name,index)=>{
 const button=$('tab-'+name);if(!button)return;
 button.onclick=()=>selectDetailTab(name);
 button.onkeydown=event=>{
  const target={ArrowLeft:(index+detailTabs.length-1)%detailTabs.length,ArrowRight:(index+1)%detailTabs.length,Home:0,End:detailTabs.length-1}[event.key];
  if(target===undefined)return;event.preventDefault();selectDetailTab(detailTabs[target],true);
 };
});
async function openTask(runId,taskId){
 $('evidence-acceptance')?.remove();
 closePlatformTask();
 stopStream();diagnosisHistory=null;const generation=++detailGeneration;selected={runId,taskId};events=new Map();cursor=0;$('list').hidden=true;$('detail').hidden=false;notice('');
 workbench?.reset();
 $('overview').replaceChildren(text('p','正在读取任务详情…','muted'));
 selectDetailTab('process');$('timeline-panel').open=false;$('artifacts-panel').open=false;
 await loadDetail();if(!selected||generation!==detailGeneration)return;
 await loadEvents(Math.max(0,(selected.outcome.lastEventSequence||0)-64));if(!selected||generation!==detailGeneration)return;
 if(!$('pane-diagnosis')?.hidden||!$('pane-workbench')?.hidden)void loadDiagnosisHistory();
 await loadFiles();if(selected&&generation===detailGeneration)startStream();
}
function facts(values){const dl=document.createElement('dl');dl.className='facts';for(const [name,value]of values){const div=document.createElement('div');div.append(text('dt',name),text('dd',value));dl.append(div);}return dl;}
function taskProgress(task,rows){
 const out=task.outcome;
 if(terminalStatuses.has(out.status))return labels[out.status];
 if(stopPending(out))return '正在停止任务，等待执行器确认';
 if(task.modelWait){
  if(task.modelWait.resumeRequestedAt)return '正在接续任务';
  return task.executionPhase==='PAUSED_BUDGET'?'本阶段额度已用完，等待授权继续':'等待模型服务恢复';
 }
 if(reconciliationPending(out))return '正在核对上一次执行结果';
 if(out.status==='CREATED')return '等待调度';
 const active=rows.findLast(row=>Object.hasOwn(progressLabels,row.type));
 if(active)return compressionLabel(active)||progressLabels[active.type];
 if(out.usage?.consumed?.modelCalls>0||out.usage?.consumed?.toolCalls>0)return '任务执行中，等待新的业务进度';
 const activity=task.workflow?.pendingActivities?.find(row=>row.attempt>1);
 if(activity)return `等待首个模型请求 · 调度第 ${activity.attempt} 次尝试`;
 if(task.workflow?.pendingActivities?.some(row=>row.state==='PENDING_ACTIVITY_STATE_SCHEDULED'))return '等待调度活动启动';
 return task.sessionId?'会话已分配，等待首个模型请求':'Worker 已接手，正在建立原生会话';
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
 if(!selected)return;const generation=detailGeneration,key=selected.runId+'\0'+selected.taskId,result=await request(route());if(!selected||generation!==detailGeneration||key!==selected.runId+'\0'+selected.taskId)return;
 const openErrors=expandedErrors($('overview'));
 selected={...selected,...result,modelWait:result.modelWait??null,executionPhase:result.executionPhase??null};
 const out=result.outcome;
 const pausedBudget=result.executionPhase==='PAUSED_BUDGET';
 const status=result.modelWait?(result.modelWait.resumeRequestedAt?'RECOVERING_MODEL':pausedBudget?'PAUSED_BUDGET':'WAITING_MODEL'):out.status;
 const heading=text('div','','task-heading');
 const label=(studioSource(selected.runId)?studioLabel(selected.runId)+' · ':'')+codingTitle(selected.runId,result.name||result.userTask);
 const inputText=result.userTask?.startsWith(result.name)?result.userTask:[result.name,result.userTask].filter(Boolean).join('\n');
 const verdict=nativeVerdict(selected,events.values());
 heading.append(badge(monitorState(selected,status,verdict),stopPending(out),reconciliationPending(out),out.reasonCode),inputHeading($('overview'),selected.taskId,label,inputText));
 $('overview').replaceChildren(heading);
 if(!candidate&&$('pane-run'))renderRunMetrics($('pane-run'),selected);

 renderProgress();
 $('overview').append(facts([['执行引擎',engineName(result.engineType)],['创建时间',date(out.createdAt)],['启动时间',date(out.startedAt)],['已执行时间',elapsed(out)],['本回合请求',number(out.usage?.consumed?.modelCalls)]]));
 if(out.status==='FAILED'&&out.summary)$('overview').append(text('p',diagnosticText(out.summary),'error'));
 const delivery={ARCHIVED:'已归档',PARTIAL_ARCHIVE:'部分归档',PARTIALLY_ARCHIVED:'已归档部分产物',PARTIAL_ARCHIVE_FAILED:'部分产物归档失败',PENDING:'等待交付',NOT_ARCHIVED:'未归档',NOT_APPLICABLE:'不适用'};
 $('overview').append(facts([['原生回合',verdict==='COMPLETED'?'已完成':verdict==='FAILED'?'执行失败':'尚无完成回执'],
  ['技术交付',delivery[result.formalArtifactDeliveryStatus]||'未记录']]));
 const technicalOpen=$('overview').dataset.technicalOpen==='true',technical=document.createElement('details');
 technical.open=technicalOpen;
 technical.ontoggle=()=>{if(technical.isConnected)$('overview').dataset.technicalOpen=String(technical.open);};
 const actualModels=[...new Set((result.modelReceipts||[]).map(row=>row.providerModel).filter(Boolean))];
 technical.append(textHeading('技术详情'),facts([['Task ID',result.taskId],['Run ID',result.runId],
  ['引擎版本',result.engineVersion],['实际模型',actualModels.join('、')||'未收到模型回执'],
  ['原生 Session',result.coreSessionId||'未建立'],['Turn ID',result.observedRoundId]]));
 if(result.technicalObjective)technical.append(text('h3','提交给 Agent 的任务指令'),text('pre',result.technicalObjective,'wb-user-task'));
 if(result.workflow)technical.append(facts([['Workflow ID',result.workflowId||result.workflow.workflowId],['Temporal',result.workflow.workflowStatus||result.workflow.availability],['Node',result.nodeId||'QUEUED'],['Execution Epoch',result.executionEpoch||'--']]));
 if(!candidate&&result.modelWait)renderModelWait(result.modelWait,pausedBudget);
 if(!candidate&&!terminalStatuses.has(out.status)){const stop=text('button',stopPending(out)?'\u91cd\u8bd5\u505c\u6b62':'\u505c\u6b62\u4efb\u52a1','danger');stop.disabled=stopBusy;stop.onclick=()=>stopTasks([result]);$('overview').append(stop);}
 $('overview').append(technical);
 if(result.continuationParentTask){
  const prior=text('button','查看上一轮');
  prior.onclick=()=>openTask(result.runId,result.continuationParentTask).catch(error=>notice(error.message));
  $('overview').append(prior);
 }
 if(!candidate&&result.canFollowUp){
  const next=text('button','继续本会话');
  next.onclick=()=>startFollowUp(result);
  $('overview').append(next);
 }
 if(candidate&&typeof out.fixtureValidationPassed==='boolean')$('overview').append(facts([['Independent fixture verification',out.fixtureValidationPassed?'PASSED':'FAILED']]));
 const failure=out.status==='FAILED'&&failedModelReceipts(result.modelReceipts).at(-1);
 if(failure)$('overview').append(text('p','模型调用失败：'+modelErrorDetail(failure),'error'));
 const original=failure?.providerErrorMessage?failure:receiptRows(result.clineModelErrors)[0];
 if(out.status==='FAILED')appendError($('overview'),original,'latest',openErrors);
 renderModels(result.modelReceipts,result.requestedReasoningEffort);renderExecutions(result.executions);renderRepairs();renderDiagnosis();workbench?.detail(result);
}
let pendingTurn;
const followDialog=$('follow-up'),followForm=$('follow-up-form');
const followQuestion=followForm.elements.instruction,followSend=followForm.querySelector('[type=submit]');
function syncFollowUp(){
 const busy=followForm.getAttribute('aria-busy')==='true';
 followSend.disabled=busy||!followQuestion.value.trim();
 const count=$('follow-count');
 if(count)count.textContent=number(followQuestion.value.length)+' / '+number(followQuestion.maxLength);
}
function startFollowUp(task){
 pendingTurn={task,requestId:newRequestId()};
 followForm.reset();
 $('follow-up-status').textContent='';
 syncFollowUp();
 followDialog.showModal();
 followQuestion.focus();
}
followQuestion.oninput=syncFollowUp;
followQuestion.onkeydown=event=>{
 if(event.key==='Enter'&&!event.isComposing&&(event.ctrlKey||event.metaKey)){
  event.preventDefault();
  if(!followSend.disabled)followForm.requestSubmit();
 }
};
followDialog.oncancel=event=>{if(followQuestion.readOnly)event.preventDefault();};
followDialog.onclose=()=>{pendingTurn=null;};
$('close-follow-up').onclick=()=>followDialog.close();
$('dismiss-follow-up')?.addEventListener('click',()=>followDialog.close());
followForm.onsubmit=async event=>{
 event.preventDefault();
 if(!pendingTurn||followSend.disabled||!followQuestion.value.trim())return;
 const {task,requestId}=pendingTurn,delivery=followForm.elements.delivery.value;
 const controls=followForm.querySelectorAll('button[type=button],fieldset,select');
 const setBusy=busy=>{
  followForm.setAttribute('aria-busy',String(busy));
  followQuestion.readOnly=busy;
  for(const control of controls)control.disabled=busy;
  syncFollowUp();
 };
 setBusy(true);
 $('follow-up-status').textContent='正在提交新一轮…';
 let turn;
 try{
  const endpoint='/api/v1/coding/tasks/runs/'+encodeURIComponent(task.runId)+'/'+encodeURIComponent(task.taskId)+'/follow-up';
  turn=await request(endpoint,{body:{requestId,instruction:followQuestion.value,
   ...(delivery==='inherit'?{}:{artifactTypes:[delivery]})}});
 }catch(error){
  $('follow-up-status').textContent=agentLabel(error.message);
  return;
 }finally{setBusy(false);}
 followDialog.close();
 try{await openTask(turn.runId,turn.taskId);}catch(error){notice(error.message);}
};
function renderModelWait(wait,pausedBudget){
 const overview=$('overview');
 overview.append(facts([['暂停原因',pausedBudget?'本阶段模型调用额度已用完':wait.reason],['开始等待',date(wait.waitingSince)]]));
 if(wait.resumeRequestedAt)return;
 const resume=text('button',pausedBudget?'授权下一阶段并继续':'恢复模型任务');
 resume.onclick=async()=>{
  const url=route('/resume-model');resume.disabled=true;
  try{await request(url,{body:{}});if(selected&&route('/resume-model')===url)await loadDetail();}
  catch(error){notice(error.message);resume.disabled=false;}
 };
 overview.append(resume);
}
async function loadEvents(after=0,before=null){
 const generation=detailGeneration,url=route('/events')+'?'+(before===null?'afterSequence='+after:'beforeSequence='+before)+'&limit=128';
 const data=await request(url);if(selected&&generation===detailGeneration)mergeEvents(data.events);
}
function mergeEvents(rows){for(const row of rows||[]){if(!Number.isSafeInteger(row.sequence))continue;events.set(row.sequence,row);cursor=Math.max(cursor,row.sequence);}renderTimeline();renderRepairs();renderDiagnosis();refreshWorkbenchEvents();}
function detailButton(assetId,label='查看原始回执'){const button=text('button',label);button.onclick=()=>preview(assetId,label).catch(error=>notice(error.message));return button;}
// Historical projections classified every non-completed, non-cancelled outcome as failed.
function timelineEventType(row,engine,nativeStatus) {
 if(row.type!=='TASK_FAILED' && row.type!=='TASK_PARTIAL')return row.type;
 if(engine==='OPENCODE'){
  if(row.status==='BUDGET_EXCEEDED')return 'TASK_LIMIT';
  if(nativeStatus==='FAILED')return 'NATIVE_FAILED';
  if(nativeStatus==='COMPLETED')return 'DELIVERY_INCOMPLETE';
  if(row.status==='FAILED')return 'PLATFORM_STOPPED';
 }
 return row.status==='PARTIAL' ? 'TASK_PARTIAL' : row.type;
}
function nativeVerdict(task,rows){
 let latest=-1,verdict=task?.nativeExecution?.status||task?.nativeExecutionStatus;
 for(const row of rows){
  if(row.sequence<=latest)continue;
  const state=({'turn.completed':'COMPLETED','task.failed':'FAILED','task.accepted':'UNCONFIRMED'})[row.nativeEventType];
  if(state){latest=row.sequence;verdict=state;}
 }
 return latest<0 && task?.nativeTurnCompleted && verdict!=='FAILED'?'COMPLETED':verdict;
}
function monitorState(task,status,nativeStatus){
 if(task?.engineType!=='OPENCODE'||!['PARTIAL','FAILED','BUDGET_EXCEEDED'].includes(status))return status;
 return timelineEventType({type:'TASK_FAILED',status},task.engineType,nativeStatus);
}
function renderTimeline(){
 const fragment=document.createDocumentFragment(),rows=[...events.values()].sort((a,b)=>a.sequence-b.sequence);
 const verdict=nativeVerdict(selected,rows);
 const stage={'turn.completed':'Agent · 原生回合完成','task.failed':'原生执行失败','delivery.selection.invalid':'交付文件未通过选择校验','WORKER_STOP_CONFIRMED':'执行进程已停止',
  'worker.ready':'Worker 就绪','analysis.starter.initialized':'分析环境与 Catalog','template.query.delivered':'授权数据交付',
  'evidence.checked':'证据核对','model.request.evidence_observed':'证据回执送达模型','delivery.evidence_binding.checked':'结果证据校验',
  'native.node.validation':'交付结构校验','delivery.sealed':'产物封存','s3.delivery.uploaded':'交付产物上传',
  'native.coding.recovery.prepared':'跨 Worker 恢复','task.accepted':'任务接收'};
 const expanded=new Set([...$('timeline').querySelectorAll('details[open]')].map(item=>item.dataset.sequence));
 for(const row of rows){
  const item=text('article','','event');item.append(text('time',date(row.occurredAt)));const body=document.createElement('div');
  const phaseStatus=({'turn.completed':'COMPLETED','task.failed':'FAILED'})[row.nativeEventType]||row.observedStatus||{'tool.completed':'SUCCEEDED','tool.failed':'FAILED'}[row.nativeEventType]||row.status;
  const displayStatus=row.nativeEventType==='TASK_FINISHED'?monitorState(selected,phaseStatus,verdict):phaseStatus;
  body.append(text('strong',compressionLabel(row)||stage[row.nativeEventType]||labels[timelineEventType(row,selected?.engineType,verdict)]||row.type));
  body.append(text('small',[
   labels[displayStatus]||displayStatus,typeof row.durationMs==='number'?latency(row.durationMs):null,
   row.toolCallId?'Tool '+row.toolCallId:null,row.requestId?'请求 '+row.requestId:null
  ].filter(Boolean).join(' · '),'event-meta muted'));
  const reason=eventFailureReason(row,selected);
  if(reason)body.append(text('p',reason,'failure-reason'));
  const details=document.createElement('details');details.dataset.sequence=String(row.sequence);details.open=expanded.has(details.dataset.sequence);
  details.append(text('summary','事件 #'+row.sequence+' · '+(row.nativeEventType||'Runtime')));
  details.append(facts([['事件 ID',row.eventId],['Task ID',row.taskId],['Run ID',row.runId],
   ['Trace ID',row.traceId],['Session ID',row.sessionId],['Worker ID',row.workerId],['Tool Call ID',row.toolCallId],
   ['请求 ID',row.requestId],['状态',labels[displayStatus]||displayStatus],['进程退出码',row.exitCode]]));
  if(candidate&&row.detailAssetId)details.append(detailButton(row.detailAssetId));
  body.append(details);item.append(body);fragment.append(item);
 }
 $('timeline').replaceChildren(fragment);if(!rows.length)$('timeline').append(text('p','尚未收到执行事件。'));$('history').disabled=rows.length===0||rows[0].sequence<=1;
 renderProgress();
}
$('history').onclick=async()=>{try{const oldest=Math.min(...events.keys());if(Number.isFinite(oldest))await (candidate?loadEvents(Math.max(0,oldest-65)):loadEvents(0,oldest));}catch(error){notice(error.message);}};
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
  try{await loadDetail();if(stream===activeStream&&$('tab-workbench').getAttribute('aria-selected')==='true')await loadFiles();}catch(error){if(stream===activeStream)notice(error.message);}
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
 const message=diagnosticText(originalErrorText(row));
 if(!message)return;
 const key=JSON.stringify([selected?.runId,selected?.taskId,id]);
 const details=document.createElement('details');
 details.dataset.errorKey=key;
 details.open=expanded.has(key);
 details.append(text('summary','错误','error'),Object.assign(document.createElement('pre'),{className:'error',textContent:message}));
 container.append(details);
}
function distinctModelReceipts(value){
 const unique=new Map();
 for(const row of receiptRows(value)){
  const id=[row.nativeSessionId||row.sessionId||'',row.requestId||[row.attemptId,row.operationId].join(':')].join(':');
  unique.set(id,row);
 }
 return [...unique.values()];
}
function failedModelReceipts(value){
 return distinctModelReceipts(value).filter(row=>(row.status||row.state)==='FAILED'||row.httpStatus>=400)
  .sort((left,right)=>String(left.finishedAt||left.startedAt||'').localeCompare(String(right.finishedAt||right.startedAt||'')));
}
const reasoningUnknown='\u672a\u8bb0\u5f55';

// Time in flight is the union of observed intervals. Parallel requests may
// overlap, and gaps can include tool work, queueing and delivery.
function modelTiming(sent){
 const spans=[];
 for(const row of sent){
  const start=Date.parse(row.startedAt),end=Date.parse(row.finishedAt);
  if(Number.isFinite(start)&&Number.isFinite(end)&&end>=start)spans.push([start,end]);
 }
 spans.sort((a,b)=>a[0]-b[0]);
 let total=0,last=-Infinity,peak=0;
 for(const [start,end] of spans){
  total+=Math.max(0,end-Math.max(start,last));
  peak=Math.max(peak,end-start);
  last=Math.max(last,end);
 }
 return {count:spans.length,total,peak};
}
function renderModels(value,taskReasoning){
 const body=$('model-rows'),openErrors=expandedErrors(body);
 const openContexts=new Set([...body.querySelectorAll('details[data-context-key][open]')].map(element=>element.dataset.contextKey));
 const rows=distinctModelReceipts(value)
  .sort((left,right)=>String(left.startedAt||'').localeCompare(String(right.startedAt||'')));
 const previousInput=new Map();
 body.replaceChildren();
 const sent=rows.filter(row=>row.providerDispatched!==false);
 const timing=modelTiming(sent);
 const values=fn=>sent.map(fn).filter(value=>typeof value==='number'&&Number.isFinite(value));
 function usage(field){const known=values(row=>row.usage?.[field]);return known.length?number(known.reduce((a,b)=>a+b,0))+' · '+known.length+' / '+sent.length+' 次':'—';}
 function average(fn){const known=values(fn);return known.length?latency(known.reduce((a,b)=>a+b,0)/known.length)+' · '+known.length+' / '+sent.length+' 次':'—';}
 const first=receiptRows(selected?.executions).filter(row=>row.pythonObserved===true)
  .sort((a,b)=>String(a.startedAt||a.finishedAt||'').localeCompare(String(b.startedAt||b.finishedAt||'')))[0];
 const pythonFirst=first?.exceptionSummary||first?.pythonExceptionWithZeroShellExit===true?'失败 · 0 / 1':
  first&&Number.isInteger(first.exitCode)?rateText({numerator:first.exitCode===0?1:0,denominator:1}):'—';
 $('usage').replaceChildren(facts([
  ['模型',([...new Set(sent.map(row=>row.providerModel||row.model||row.selectedModel).filter(Boolean))]).join('、')||'—'],
  ['模型版本',([...new Set(sent.map(row=>row.modelVersion).filter(Boolean))]).join('、')||'—'],
  ['实际模型请求',number(selected?.observed?.gatewayRequests??(sent.length||null))],
  ['输入 Token',usage('inputTokens')],['输出 Token',usage('outputTokens')],['总 Token',usage('totalTokens')],
  ['缓存读 Token',usage('cacheReadTokens')],['缓存写 Token',usage('cacheWriteTokens')],
  ['结算 Token',number(selected?.settlement?.settledTokens)],['平均首 Token 延迟',average(row=>row.responseTiming?.firstModelDeltaMs)],
  ['模型请求耗时（并发去重）',timing.count?latency(timing.total)+' · '+timing.count+' / '+sent.length+' 次':'—'],
  ['最长模型请求',timing.count?latency(timing.peak):'—'],['推理 Token',usage('reasoningTokens')],
  ['平均请求耗时',average(row=>row.durationMs??row.durationMillis)],['工具调用成功率',rateText(selected?.observed?.toolRate)],
  ['工具调用次数',number(selected?.observed?.toolCalls)],['Python 执行次数',number(selected?.observed?.pythonExecutions)],
  ['Python 首次执行',pythonFirst],['任务推理档位',reasoningLabels[taskReasoning]||reasoningUnknown]
 ]));
 for(const row of rows){const usage=row.usage||{},tr=document.createElement('tr'),model=document.createElement('td');model.append(text('span',row.providerModel||row.model||row.selectedModel||'未提供'),text('small',row.requestId||row.operationId));
  if(row.gatewayRequestId)model.append(text('small','Gateway '+row.gatewayRequestId));
  if(row.providerRequestId)model.append(text('small','上游请求 ID '+row.providerRequestId));
  if(row.modelAttemptId)model.append(text('small',row.modelAttemptId));
  if(row.executionStage==='COMPACTION'){
   const excerpt=row.checkpointFallback==='TRANSCRIPT_EXCERPT';
   model.append(text('strong',excerpt?'上下文压缩 · 摘要达到上限，已改用对话摘录':row.finishReason==='length'?'上下文压缩 · 摘要达到输出上限':'上下文压缩',!excerpt&&row.finishReason==='length'?'error':''));
   model.append(text('small','输出上限 '+number(row.requestedOutputTokens)+' · 实际输出 '+number(usage.outputTokens)
    +' · 推理 Token '+number(usage.reasoningTokens)+' · 正文 Token '+number(row.nonReasoningOutputTokens)));
   model.append(text('small','压缩输入省略字符 '+number(row.checkpointOmittedChars)+' · 结束原因 '+(row.finishReason||'未记录')));
  }
  const context=row.requestContext;
  if(context?.reasoningOffObservation==='REASONING_OBSERVED')
   model.append(text('strong','请求关闭思考，仍观测到推理输出','error'));
  if(context?.requestBytes!=null){
   const detail=document.createElement('details');
   const session=row.nativeSessionId||row.sessionId||selected?.sessionId||'';
   detail.dataset.contextKey=JSON.stringify([selected?.runId,selected?.taskId,session,row.requestId||row.operationId]);
   detail.open=openContexts.has(detail.dataset.contextKey);
   const previous=previousInput.get(session);
   const delta=Number.isInteger(usage.inputTokens)&&Number.isInteger(previous)?usage.inputTokens-previous:null;
   if(row.providerDispatched!==false&&Number.isInteger(usage.inputTokens))previousInput.set(session,usage.inputTokens);
   detail.append(text('summary',`请求上下文 · ${number(context.requestBytes)} B`),facts([
    ['较上一条有计量的请求输入 Token',delta==null?'—':`${delta>0?'+':''}${number(delta)}`],
    ['消息数',number(context.messageCount)],['请求内完全重复的消息',rateText({numerator:context.duplicateMessageCount,denominator:context.messageCount})],
    ['系统与开发者指令字符',number(context.systemChars)],['最新用户消息字符',number(context.userChars)],
    ['Runtime 分析指令字符',number(context.runtimeInstructionChars)],['历史消息字符',number(context.historyChars)],
    ['工具定义字符',number(context.toolsChars)],['工具回执字符',number(context.toolResultChars)],
    ...(context.compaction?[
     ['请求阶段','上下文压缩'],
     ['原生请求输出上限',context.nativeMaxOutputTokens==null?'未指定':number(context.nativeMaxOutputTokens)],
     ['平台转发输出上限',context.forwardedMaxOutputTokens==null?'未指定':number(context.forwardedMaxOutputTokens)]
    ]:[]),
    ['实际思考开关',context.enableThinking===false?'关闭':context.enableThinking===true?'开启':'未记录'],
    ['供应商推理 Token',number(usage.reasoningTokens)],
    ['携带历史推理字符',number(context.reasoningHistoryChars)],['省略历史推理字符',number(context.omittedReasoningChars)],
    ['Skill 回执字符',number(context.skillsChars)],['Catalog 回执字符',number(context.catalogResultChars)],
    ['输入文件读取回执字符',number(context.inputReadChars)],['混合读取回执字符',number(context.mixedReadChars)],
    ['源码读取回执字符',number(context.sourceReadChars)],['重复源码读取字符',number(context.repeatedSourceReadChars)],
    ['编辑参数字符',number(context.codeEditArgumentChars)]
   ]));
   model.append(detail);
  }
  const requestReceipts=receiptRows(context?.toolResults);
  const responseCalls=Array.isArray(row.observedOutput?.toolCallIds)?row.observedOutput.toolCallIds:[];
  if(requestReceipts.length||responseCalls.length){
   const trace=document.createElement('details');
   trace.append(text('summary','工具调用 ID 与实发回执'));
   for(const id of responseCalls)trace.append(text('small',`模型发起 ${id}`));
   for(const receipt of requestReceipts)trace.append(text('small',`发往模型 ${receipt.callId} · ${number(receipt.bytes)} B · ${receipt.sha256}`));
   if(row.requestContext?.toolResultObservationTruncated)trace.append(text('small','仅展示最近的回执'));
   model.append(trace);
  }
  const total=usage.totalTokens;
  const state=row.status||row.state||'STARTED',status=text('td',state);
  if(state==='FAILED'||row.httpStatus>=400){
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
  tr.append(model,status,text('td',`${reasoningLabels[row.requestedReasoningEffort]||reasoningUnknown} / ${effective}`),text('td',number(usage.inputTokens)),text('td',number(usage.outputTokens)),text('td',number(total)),text('td',`读 ${number(usage.cacheReadTokens)} / 写 ${number(usage.cacheWriteTokens)}`),text('td',latency(row.responseTiming?.firstModelDeltaMs)),text('td',latency(row.durationMs??row.durationMillis)));$('model-rows').append(tr);}
}
function renderExecutions(value){
 $('executions').replaceChildren();
 const rows=receiptRows(value);
 for(const row of rows){
  const id=row.recordId||row.executionId||row.toolCallId;
  const box=document.createElement('details');
  box.append(text('summary','Python 回执'+(id?' · '+id:'')),facts([['开始',date(row.startedAt)],['结束',date(row.finishedAt)],
   ['状态',row.status],['耗时',duration(row.durationMs??row.durationMillis)],['Shell 退出码',row.exitCode],
   ['Python 异常',row.exceptionSummary?'已记录':'—']]));
  if(row.exceptionSummary||row.exitCode!=null&&Number(row.exitCode)!==0||row.status==='FAILED'){
   box.open=true;
   const reason=diagnosticText(row.exceptionSummary)||diagnosticText(row.errorSummary)||'未记录具体异常，请检查该次执行的标准错误输出。';
   box.append(text('p',reason,'failure-reason'));
  }
  if(candidate&&row.detailAssetId)box.append(detailButton(row.detailAssetId,'查看原始命令回执'));
  for(const stream of ['stdout','stderr'])if(row[stream+'AssetId'])box.append(detailButton(row[stream+'AssetId'],stream));
  for(const source of row.sourceSnapshots||[])if(source.assetId)box.append(detailButton(source.assetId,source.path||'源码'));
  $('executions').append(box);
 }
 if(!rows.length)$('executions').append(text('p','暂无执行回执。','muted'));
}
// The timeline initially contains only the tail. Read older pages on demand without
// changing its scroll position or advancing the live stream cursor.
let diagnosisHistory;
async function loadDiagnosisHistory(){
 if(candidate||!selected?.outcome||selected.engineType!=='OPENCODE')return;
 const generation=detailGeneration;
 if(diagnosisHistory?.generation===generation&&!diagnosisHistory.error&&
   (diagnosisHistory.loading||diagnosticEvents().length>=Number(selected.outcome.lastEventSequence)))return;
 const state=diagnosisHistory={generation,rows:new Map(),loading:true};
 renderDiagnosis();
 try{
  let before=Number(selected.outcome.lastEventSequence||0)+1;
  for(const sequence of events.keys())before=Math.min(before,sequence);
  while(before>1){
   const data=await request(route('/events')+'?beforeSequence='+before+'&limit=128');
   if(!selected||generation!==detailGeneration)return;
   const page=data.events.filter(row=>Number.isSafeInteger(row.sequence)&&row.sequence>0&&row.sequence<before);
   if(!page.length)throw Error('事件分页未推进');
   for(const row of page)state.rows.set(row.sequence,row);
   before=Math.min(...page.map(row=>row.sequence));
  }
 }catch(error){state.error=[diagnosticText(error.message)||'接口未返回详细原因',error.httpStatus&&'HTTP '+error.httpStatus,error.apiCode].filter(Boolean).join(' · ');}
 finally{
  state.loading=false;
  if(selected&&generation===detailGeneration){
   refreshWorkbenchEvents();
   if(state.error&&!$('pane-workbench')?.hidden)notice('历史事件加载未完成，可点击加载更早事件重试。'+state.error);
   renderDiagnosis();renderRepairs();
  }
 }
}
function refreshWorkbenchEvents(){
 const history=diagnosisHistory?.generation===detailGeneration?diagnosisHistory.rows:null;
 workbench?.events(history?.size?new Map([...history,...events]):events);
}
function diagnosticEvents(){
 const history=diagnosisHistory?.generation===detailGeneration?diagnosisHistory.rows:[];
 return [...new Map([...history,...events]).values()].sort((a,b)=>a.sequence-b.sequence);
}
function verifiedRepairs(task){
 return receiptRows(task.repairs).filter(row=>row.verified===true&&row.failureEventId&&row.editEventId&&row.executionEventId);
}
// Keep original failed receipts. Only a later successful execution can corroborate recovery.
function toolRecovery(calls){
 const later=new Map(),recovered=new Map(),rechecked=new Map();
 for(const call of [...calls].sort((a,b)=>b.sequence-a.sequence)){
  if(!call.sequence||!call.receipt||!['失败','成功'].includes(call.status))continue;
  const browser=call.tool==='runtime_browser_test';
  if(!browser&&call.tool!=='runtime_python_execute')continue;
  const r=call.receipt;
  const path=browser?r.entry:call.paths?.length===1?call.paths[0]:null;
  if(typeof path!=='string'||!path||!call.sessionId||String(call.toolCallId).startsWith('delivery-browser-'))continue;
  const passed=call.status==='成功';
  if(!browser){
   if(!path.endsWith('.py')||passed&&r.exitCode!==0)continue;
   const key=JSON.stringify([call.recoverySession,call.tool,path]);
   if(passed)later.set(key,call.sequence);
   else if(later.has(key))recovered.set(call.sequence,later.get(key));
   continue;
  }
  if(!/^[a-f0-9]{64}$/.test(r.entrySha256||''))continue;
  const views=Array.isArray(r.reports)?r.reports:[r];
  const failed=views.filter(v=>v?.status==='FAILED');
  const matched=[],similar=[];
  for(const v of views){
   if(!v?.viewport||v.reused)continue;
   const key=JSON.stringify([call.recoverySession,call.tool,path,r.entrySha256,v.viewport]);
   const exact=/^[a-f0-9]{64}$/.test(v.checkSha256||'')?key+v.checkSha256:null;
   if(v.status==='PASSED'){
    later.set(key,call.sequence);
    if(exact)later.set(exact,call.sequence);
   }else if(v.status==='FAILED'){
    if(exact&&later.has(exact))matched.push(later.get(exact));
    if(later.has(key))similar.push(later.get(key));
   }
  }
  if(!passed&&failed.length){
   if(matched.length===failed.length)recovered.set(call.sequence,Math.max(...matched));
   else if(similar.length===failed.length)rechecked.set(call.sequence,Math.max(...similar));
  }
 }
 return {recovered,rechecked};
}
function openCodeDiagnosis(task,rows){
 const calls=new Map(),executed=new Set(),modified=new Map(),reruns=[];
 const key=(session,id)=>JSON.stringify([session,id]);
 const pathOf=value=>String(value).replace(/\\/g,'/').replace(/^(?:.*\/workspace\/|\.\/)/,'');
 const source=/\.(?:py|js|mjs|jsx|ts|tsx|sql|sh|r|java|go|rs|cpp|c|cs|rb|scala|ipynb)$/i;
 for(const row of rows){
  const session=row.sessionId||row.workbench?.nativeSessionId;
  if(!session||row.taskId&&row.taskId!==task.taskId||row.runId&&row.runId!==task.runId)continue;
  if(row.type==='COMMAND_COMPLETED'||row.type==='COMMAND_FAILED'){
   let args=row.workbench?.arguments;
   if(typeof args==='string')try{args=JSON.parse(args);}catch{args=[];}
   const script=Array.isArray(args)?args.find(arg=>!String(arg).startsWith('-')):null;
   if(script){
    const path=pathOf(script);
    if(!source.test(path))continue;
    const file=key(session,path);
    if(modified.has(file)){
     reruns.push({path,edit:modified.get(file),execution:row.sequence,status:row.exitCode});
     modified.delete(file);
    }
    executed.add(file);
   }
  }
  if(!row.toolCallId||!['tool.started','tool.completed','tool.failed'].includes(row.nativeEventType))continue;
  const id=key(session,row.toolCallId);
  const call=calls.get(id)||{sessionId:session,toolCallId:row.toolCallId,status:'未收到执行结果'};
  calls.set(id,call);
  call.tool=row.tool||call.tool;
  call.occurredAt=row.nativeOccurredAt||row.occurredAt;
  const paths=row.workbench?.paths;
  if(Array.isArray(paths)&&paths.length)call.paths=paths.map(pathOf);
  else if(row.path)call.paths=[pathOf(row.path)];
  if(row.nativeEventType==='tool.started'){call.start=row;continue;}
  call.end=row;
  call.status=row.nativeEventType==='tool.failed'?'失败':'成功';
  call.sequence=row.sequence;
  call.recoverySession=JSON.stringify([session,row.workbench?.nativeSessionId||session]);
  if(['runtime_browser_test','runtime_python_execute'].includes(call.tool)){
   const raw=row.workbench?.result||row.workbench?.error;
   try{call.receipt=typeof raw==='string'?JSON.parse(raw):raw;}catch{call.receipt=null;}
   if(call.tool==='runtime_python_execute'&&call.status==='失败')call.receipt={};
  }
  call.edit=['editor','apply_patch','edit','write','multiedit','multi_edit'].includes(call.tool)
   && (call.paths?.length?call.paths.some(path=>source.test(path)):call.tool!=='write');
  if(call.edit&&call.status==='成功')for(const path of call.paths||[]){
   const file=key(session,path);
   if(executed.has(file))modified.set(file,row.sequence);
  }
 }
 // Reconcile model-side calls separately. Missing native events cannot prove success.
 const proposed=new Set(),returned=new Set(),emptyArrays=new Set();
 // SHA-256 of the exact UTF-8 bytes of [] (historical receipts omit raw output).
 const emptyDigest='4f53cda18c2baa0c0354bb5f9a3ecbe5ed12ab4d8e11ba873c2f11161202b945';
 // Count a result once, even if the same context is sent on later turns.
 for(const model of receiptRows(task.modelReceipts).slice().sort((a,b)=>Date.parse(a.startedAt)-Date.parse(b.startedAt))){
  if(model.providerDispatched!==true||!model.requestId||model.taskId&&model.taskId!==task.taskId)continue;
  const session=model.nativeSessionId||model.sessionId;
  if(!session)continue;
  for(const input of receiptRows(model.requestContext?.toolResults)){
   const id=key(session,input.callId);
   if(proposed.has(id)&&/^[a-f0-9]{64}$/i.test(input.sha256||'')){
    returned.add(id);
    if(input.sha256===emptyDigest)emptyArrays.add(id);
   }
   const call=calls.get(id);
   if(!call||call.requestId||!/^[a-f0-9]{64}$/i.test(input.sha256||''))continue;
   Object.assign(call,{requestId:model.requestId,receiptSha256:input.sha256,observedAt:model.startedAt||model.timestamp});
   if(call.end?.failureEvidenceSha256){
    call.failureEvidenceMatch=!input.failureEvidenceSha256?'UNVERIFIED':
     input.failureEvidenceSha256===call.end.failureEvidenceSha256?'MATCH':'DIFFERENT';
   }
  }
  const output=model.observedOutput;
  if(output?.toolNames?.length===1&&output.toolNames[0]==='execute'){
   for(const id of receiptRows(output.toolCallIds))if(typeof id==='string'&&id)proposed.add(key(session,id));
  }
 }
 const execution={proposed:proposed.size,returned:returned.size,empty:emptyArrays.size,
  missingEvents:[...proposed].filter(id=>!calls.has(id)).length};
 const evidence=[...calls.values()];
 const recovery=toolRecovery(evidence);
 for(const call of evidence)delete call.receipt;
 return {...recovery,evidence,reruns,execution,delivered:evidence.filter(call=>call.requestId).length,
  edits:evidence.filter(call=>call.edit&&call.status==='成功').length,
  failures:evidence.filter(call=>call.edit&&call.status==='失败').length};
}
// The workbench already has an owner-scoped preview. Only project protocol
// facts into diagnostics and downloads, never raw command bodies or stderr.
function shellEvidence(start,end){
 const facts={};
 const cmd=start?.workbench?.command;
 if(typeof cmd==='string'){
  const program=cmd.match(/^\s*(?:\/(?:usr\/)?bin\/)?(curl|wget|python3?|node|bash|sh|ls|cat|head|tail|grep|find|wc|sed|awk|jq|git|pip3?)\b(?=\s|$)/)?.[1];
  if(program){
   facts.program=program;
   if(program==='curl'){
    const limit=cmd.match(/^\s*(?:\/(?:usr\/)?bin\/)?curl\s+(?:-[sSLf]+\s+)*(?:-m\s+|--max-time[= ])(\d{1,6})(?=\s|$)/);
    if(limit)facts.maxTimeSeconds=Number(limit[1]);
   }
  }
 }
 if(end?.nativeEventType!=='tool.failed')return facts;
 const trace=String(end.workbench?.stderr||'');
 const curl=trace.match(/^curl: \((\d{1,3})\) /m);
 const kind=trace.match(/^(?:[\w.]+\.)?(TypeError|KeyError|ValueError|ImportError|ModuleNotFoundError|FileNotFoundError|PermissionError|SyntaxError|NameError|IndexError|RuntimeError|TimeoutError|AttributeError|OSError):/m);
 if(curl){
  facts.curlCode=Number(curl[1]);
  facts.detail=({5:'无法解析代理主机名',6:'无法解析目标主机名（DNS）',7:'无法连接目标主机',22:'HTTP 请求失败',28:'请求超时',35:'TLS 握手失败',60:'证书校验失败'})[facts.curlCode]||'请求失败';
 }else if(kind){
  facts.detail=kind[1];
  const lines=[...trace.matchAll(/^\s*File "[^"\r\n]+", line (\d{1,8})/gm)];
  if(lines.length)facts.line=Number(lines.at(-1)[1]);
 }else{
  for(const message of ['Permission denied','No such file or directory','command not found','Connection refused','Temporary failure in name resolution','No space left on device']){
   if(trace.includes(message)){facts.detail=message;break;}
  }
 }
 if(Number.isInteger(end.workbench?.exitCode))facts.exitCode=end.workbench.exitCode;
 return facts;
}
function auditRecord(call,events,metrics){
 const {start,end}=call;
 const part=row=>!row?{archive:'EVENT_MISSING'}:events[row.sequence]||{archive:row.detailAssetId?'UNAVAILABLE':'NOT_ARCHIVED'};
 const input=part(start),output=part(end);
 const startedAt=start?.nativeOccurredAt||start?.occurredAt,endedAt=end?.nativeOccurredAt||end?.occurredAt;
 const elapsed=Date.parse(endedAt)-Date.parse(startedAt);
 const state=!end?'NO_RESULT':end.nativeEventType==='tool.failed'?'FAILED':
  output.diagnostics?.resultError?'RESULT_ERROR':'RETURNED';
 return {tool:call.tool,sessionId:call.sessionId,nativeSessionId:end?.workbench?.nativeSessionId||start?.workbench?.nativeSessionId,
  toolCallId:call.toolCallId,state,startSequence:start?.sequence,endSequence:end?.sequence,startedAt,endedAt,
  durationMs:end?.durationMs??output.durationMs??(elapsed>=0?elapsed:null),input,output,
  ...(call.tool==='shell'?{shell:shellEvidence(input.archive==='AVAILABLE'?start:null,output.archive==='AVAILABLE'?end:null)}:{}),
  delivery:{confirmed:!!call.observedAt,failureEvidenceMatch:call.failureEvidenceMatch,executionState:end?.executionState,requestId:call.requestId,observedAt:call.observedAt,sha256:call.receiptSha256},
  verifiedRetrySequence:metrics.recovered.get(end?.sequence),laterCheckSequence:metrics.rechecked.get(end?.sequence)};
}
async function readAuditBatch(calls,metrics,path){
 const ids=[...new Set(calls.flatMap(c=>[c.start,c.end]).filter(r=>r?.detailAssetId&&Number.isSafeInteger(r.sequence)).map(r=>r.sequence))];
 const events=ids.length?await request(path+'?audit=true&sequences='+ids.join(',')):{};
 return calls.map(call=>auditRecord(call,events,metrics));
}
function auditActions(host,calls,metrics,single=false){
 const generation=detailGeneration,task=selected,path=route('/tool-feedback');
 const active=()=>generation===detailGeneration&&task.taskId===selected?.taskId&&task.runId===selected?.runId;
 const bar=document.createElement('div'),info=text('small','','muted');
 const pane=document.createElement('div');
 const button=(label,action)=>{
  const btn=text('button',label);btn.type='button';bar.append(btn,' ');
  btn.onclick=async()=>{
   btn.disabled=true;info.textContent='正在读取脱敏记录…';
   try{await action();}
   catch(e){if(active())info.textContent='读取或保存失败，请重试。'+e.message;}
   finally{btn.disabled=false;}
  };
 };
 async function save(errorsOnly){
  const parts=[];let count=0,missing=0;
  const header={schema:'tool-audit.v1',taskId:task.taskId,runId:task.runId,exportedAt:new Date().toISOString(),
   scope:single?'single':errorsOnly?'errors':'all',sourceCalls:calls.length,
   notice:'任务事件脱敏诊断。RETURNED 仅表示工具已返回。未归档、隐藏或截断的内容无法还原。'};
  for(let i=0;i<calls.length;i+=8){
   if(!active())return;
   const batch=await readAuditBatch(calls.slice(i,i+8),metrics,path);
   for(const record of batch){
    if(record.input.archive!=='AVAILABLE'||record.output.archive!=='AVAILABLE')missing++;
    if(errorsOnly&&!['FAILED','RESULT_ERROR'].includes(record.state))continue;
    parts.push(new Blob([count++?',\n':'',JSON.stringify(record)]));
   }
   info.textContent='已核对 '+Math.min(i+8,calls.length)+' / '+calls.length;
  }
  if(!active())return;
  const note=missing?'，其中 '+missing+' 次调用的起止事件或归档不完整':'';
  if(!count){info.textContent='未发现已确认的异常'+note;return;}
  const meta={...header,missingArchivesOrEvents:missing,exportedCalls:count};
  const blob=new Blob([JSON.stringify(meta).slice(0,-1),',"calls":[\n',...parts,'\n]}'],{type:'application/json'});
  const link=document.createElement('a');
  link.href=URL.createObjectURL(blob);
  link.download='tool-audit-'+task.taskId.replace(/[^a-z0-9_-]/gi,'_')+'-'+(single?(calls[0].end||calls[0].start).sequence:header.scope)+'.json';
  link.click();setTimeout(()=>URL.revokeObjectURL(link.href),30000);
  info.textContent='已导出 '+count+' 次调用，已核对 '+calls.length+' 次'+note;
 }
 if(single)button('查看输入输出与堆栈',async()=>{
  const [record]=await readAuditBatch(calls,metrics,path);
  if(!active())return;
  pane.replaceChildren();
  const {input,output,...trace}=record;
  for(const [label,value] of [['输入',input],['输出与错误',output],['调用与恢复关联',trace]]){
   const body=JSON.stringify(value,null,2);
   const pre=text('pre',body);pre.style.maxHeight='22rem';pre.style.overflow='auto';
   const copy=text('button','复制'+label);copy.type='button';
   copy.onclick=async()=>{try{await navigator.clipboard.writeText(body);copy.textContent='已复制';}catch{copy.textContent='请手动复制';}};
   pane.append(text('strong',label),' ',copy,pre);
  }
  info.textContent='已脱敏。PossiblyTruncated 表示原始归档可能已截断。';
 });
 button(single?'导出本次调用':'导出全部调用（JSON）',()=>save(false));
 if(!single)button('仅导出异常调用',()=>save(true));
 bar.append(info);host.append(bar,pane);
}
function renderDiagnosis(){
 if(!selected||!$('judgment'))return;
 const rows=diagnosticEvents();
 const native=selected.engineType==='OPENCODE'&&!candidate;
 const history=diagnosisHistory?.generation===detailGeneration?diagnosisHistory:null;
 const missing=rows.length<Number(selected.outcome?.lastEventSequence);
 const incomplete=native&&(!history||history.loading||history.error||missing);
 const metrics=native&&!incomplete?openCodeDiagnosis(selected,rows):null;
 const hasRequests=receiptRows(selected.modelReceipts).some(row=>row.providerDispatched===true&&row.requestContext?.toolResults!=null);
 const evidence=receiptRows(selected.evidenceTrace);
 const verified=verifiedRepairs(selected);
 const metric=(value,fallback)=>number(native?(incomplete?null:value):fallback);
 $('judgment').replaceChildren(facts([
  ['任务状态',labels[monitorState(selected,selected.outcome?.status,nativeVerdict(selected,rows))]||selected.outcome?.status],
  ['技术交付状态',selected.formalArtifactDeliveryStatus],
  ...(metrics?[
   ...(metrics.execution.proposed?[
    ['模型发起 execute',number(metrics.execution.proposed)],
    ['后续请求含回执',number(metrics.execution.returned)],
    ['其中仅返回 []',number(metrics.execution.empty)],
    ['未匹配工具事件',number(metrics.execution.missingEvents)]
   ]:[]),
   ['工具失败记录',number(metrics.evidence.filter(c=>c.status==='失败').length)],
   ['同项重试已恢复',number(metrics.recovered.size)],
   ['同页后续检查通过',number(metrics.rechecked.size)]
  ]:[]),
  [native?'工具调用次数':'证据工具调用',metric(metrics?.evidence.length,selected.evidenceAcceptance?.observedCalls)],
  ['回执送达次数',metric(hasRequests||!metrics?.evidence.length?metrics?.delivered:null,selected.evidenceAcceptance?.delivery?.numerator)],
  ['成功源码编辑',metric(metrics?.edits,selected.observed?.successfulEdits)],
  ['编辑失败',metric(metrics?.failures,selected.observed?.failedEdits)],
  ['源码修改及再次执行',metric(verified.length||metrics?.reruns.length,verified.length)]
 ]));
 const host=$('evidence-trace');
 const scope=JSON.stringify([detailGeneration,selected.runId,selected.taskId,selected.readOnly,native]);
 if(host.receiptScope!==scope){
  host.receiptScope=scope;
  const status=text('p','','muted'),header=document.createElement('div');
  const controls=text('div','','receipt-controls'),list=text('div','','receipt-list');
  list.tabIndex=0;
  list.setAttribute('role','region');
  list.setAttribute('aria-label','证据回执列表');
  const count=text('span','','muted');
  controls.append(count);
  for(const [label,open] of [['全部展开',true],['全部收起',false]]){
   const button=text('button',label);
   button.type='button';
   button.onclick=()=>{
    for(const box of list.querySelectorAll(':scope > details'))box.open=open;
   };
   controls.append(button);
  }
  host.replaceChildren(status,header,controls,list);
  host.receiptView={status,header,controls,list,count,boxes:new Map()};
 }
 const view=host.receiptView;
 const {status,header,controls,list,count}=view;
 const receipts=metrics?.evidence||[];
 const total=evidence.length+receipts.length;
 status.hidden=!incomplete&&!!total;
 if(incomplete){
  status.textContent=history?.error?'历史事件读取失败，重新打开结果诊断可重试。'+history.error:
   (history&&!history.loading&&missing)?
   '事件读取不完整，请重新打开结果诊断重试。':'正在核对完整任务事件…';
  // Keep the last complete snapshot while history catches up.
  header.inert=list.inert=true;
  controls.hidden=list.hidden=!view.boxes.size;
  return;
 }
 header.inert=list.inert=false;
 controls.hidden=list.hidden=!total;
 if(!total)status.textContent='暂无可对账的证据回执。';
 const label='共 '+total+' 条';
 if(count.textContent!==label)count.textContent=label;
 const signature=JSON.stringify([evidence.length,selected.evidenceAcceptance,
  receipts.map(row=>[row.sessionId,row.toolCallId,row.start?.sequence,row.end?.sequence,row.requestId,
   row.observedAt,row.receiptSha256,metrics.recovered.get(row.sequence),metrics.rechecked.get(row.sequence)])]);
 if(view.signature!==signature){
  view.signature=signature;
  header.replaceChildren();
  if(native){
   header.append(text('p','按会话和工具调用 ID 去重。送达表示已在实际模型请求中找到对应回执和 SHA-256，未确认送达不代表执行失败。','muted'));
   if(evidence.length)header.append(text('h3','专项证据核验'),facts([
    ['证据工具调用',number(selected.evidenceAcceptance?.observedCalls)],
    ['专项回执送达次数',number(selected.evidenceAcceptance?.delivery?.numerator)]
   ]));
  }
  if(receipts.length&&!selected.readOnly){
   header.append(text('p','导出当前任务的脱敏诊断。仅异常包含执行失败和已识别的业务异常。原始正文、凭据及数据行不导出。','muted'));
   auditActions(header,receipts,metrics);
  }
 }
 const next=new Map(),top=list.scrollTop;
 const follow=top>0&&list.scrollHeight-list.clientHeight-top<=2&&total>view.boxes.size;
 let cursor=list.firstElementChild;
 function place(node){
  if(cursor!==node)list.insertBefore(node,cursor);
  cursor=node.nextElementSibling;
 }
 let wrapperBudget=96; // Batch the initial summaries. Later entries load when expanded.
 const changes=rows.filter(event=>event.type==='FILE_CHANGED');
 for(const [index,row] of [...evidence,...receipts].entries()){
  if(evidence.length&&index===evidence.length)place(view.heading??=text('h3','Agent 工具回执'));
  const later=row.observedAt?changes.filter(event=>event.sessionId===row.sessionId
   &&Date.parse(event.occurredAt)>Date.parse(row.observedAt)):null;
  const key=JSON.stringify([index<evidence.length?index:'agent',row.sessionId,row.toolCallId,row.tool]);
  const version=JSON.stringify([row,later?.map(event=>event.sequence),
   metrics?.recovered.get(row.sequence),metrics?.rechecked.get(row.sequence)]);
  const previous=view.boxes.get(key);
  if(previous?.version===version){
   next.set(key,previous);
   place(previous.box);
   continue;
  }
  const box=document.createElement('details');
  box.dataset.call=key;
  box.open=previous?.box.open||false;
  const executionStatus=({BUDGET_EXHAUSTED:'预算耗尽',SUCCEEDED:'执行成功',FAILED:'执行失败',SKIPPED:'跳过执行',NOT_EXECUTED:'未执行',
   UNKNOWN:'执行结果未知',UNVERIFIED:'已返回，执行结果未核实'})[row.end?.executionState]||(row.status==='成功'?'已返回':row.status);
  box.append(text('summary',
   [...(row.tool?[row.tool]:[]),executionStatus,row.observedAt?'已在实际请求中核对':'送达未确认',row.toolCallId].join(' · ')),
   facts([['核对时间',date(row.occurredAt)],['送达时间',date(row.observedAt)],['Session ID',row.sessionId],
    ['模型请求 ID',row.requestId],['回执 SHA-256',row.receiptSha256],
    ...(row.failureEvidenceMatch?[['错误依据核对',({MATCH:'关键错误字段一致',DIFFERENT:'关键错误字段有差异',UNVERIFIED:'模型请求中未能核实'})[row.failureEvidenceMatch]]]:[]),
    ...(row.end?.receiptState?[['工具回执',row.end.receiptState==='ERROR'?'错误回执':'已收到']]:[]),
    ...(row.end?.todoCallId?[['原生 Todo 调用',row.end.todoCallId],['进行中事项',row.end.activeItems?.map(i=>'#'+(i+1)).join('、')||'—']]:[]),
    ['同会话后续文件修改',later?.length?later.map(event=>'#'+event.sequence).join('、'):'—']]));
  const title=box.querySelector('summary');
  let receiptTitle;
  if(['execute','read','runtime_python_analysis_query'].includes(row.tool)){
   const op=text('strong',row.tool==='read'?'读取 '+(row.paths?.[0]||'文件'):row.tool==='execute'?'执行代码':'SQL 查询');
   title.replaceChildren(op,document.createTextNode(' · '+executionStatus+' · '+(row.observedAt?'已在实际请求中核对':'送达未确认')));
   title.title=row.toolCallId;
   if(row.tool!=='read')receiptTitle=op;
   box.append(text('small','调用 ID · '+row.toolCallId,'muted'));
  }
  if((row.start||row.end)&&metrics&&!selected.readOnly)auditActions(box,[row],metrics,true);
  if(row.start||row.end)toolFeedback(box,row.start,row.end,{receiptTitle,prefetch:!!receiptTitle && wrapperBudget-- > 0});
  if(row.paths?.length)box.append(text('p',row.paths.join('、'),'muted'));
  for(const candidate of row.candidates||[])
   box.append(text('p',[candidate.status,candidate.reason,candidate.reference].filter(Boolean).join(' · '),'muted'));
  next.set(key,{box,version});
  if(previous?.box===cursor)cursor.replaceWith(box);
  else place(box);
  cursor=box.nextElementSibling;
 }
 while(cursor){const stale=cursor;cursor=cursor.nextElementSibling;stale.remove();}
 view.boxes=next;
 if(follow)list.scrollTop=list.scrollHeight;
 else if(list.scrollTop!==top)list.scrollTop=top;
}
// Only use the authorized projection. Never attach the final failure to an earlier attempt.
function diagnosticText(value){
 if(typeof value!=='string')return '';
 return value.trim()
  .replace(/\bBearer\s+[\w.~+\/=-]+/gi,'Bearer [REDACTED]')
  .replace(/((?:password|passwd|secret|api[_-]?key|(?:access[_-]?|refresh[_-]?)?token|authorization|cookie)["']?\s*[:=]\s*)[^\r\n]+/gi,'$1[REDACTED]')
  .replace(/([a-z][a-z0-9+.-]*:\/\/)[^/\s:@]+:[^/\s@]+@/gi,'$1[REDACTED]@');
}
function modelFailureDetails(box,row,id,expanded){
 const message=diagnosticText(originalErrorText(row));
 if(!message){
  box.append(text('p','未记录模型错误正文，请按请求 ID 核对网关日志。','muted'));
  return;
 }
 box.append(text('p',message.length>180?message.slice(0,180)+'…':message,'failure-reason'));
 appendError(box,row,id,expanded);
}
function eventFailureReason(row,task){
 if(row.type==='MODEL_REQUEST_COMPLETED'&&row.requestId&&row.observedStatus!=='SUCCEEDED'){
  const matches=failedModelReceipts(task?.modelReceipts).filter(r=>r.requestId===row.requestId&&
   (!r.taskId||r.taskId===task.taskId)&&(!r.runId||r.runId===task.runId)&&
   (!r.sessionId||!row.sessionId||r.sessionId===row.sessionId)&&
   (!r.nativeSessionId||!row.nativeSessionId||r.nativeSessionId===row.nativeSessionId));
  if(matches.length===1)return [modelErrorDetail(matches[0]),diagnosticText(originalErrorText(matches[0]))].filter(Boolean).join(' · ');
 }
 if(!['task.failed','tool.failed'].includes(row.nativeEventType)&&
    !['ERROR_OCCURRED','COMMAND_FAILED','TASK_FAILED'].includes(row.type))return '';
 // A command summary may be a full command line. Only expose a traceback summary.
 const summary=row.nativeEventType==='task.failed'||row.type==='TASK_FAILED'||row.nativeEventType==='model.request.rejected'||row.source==='JAVA_NATIVE_CONTROL'||
  (row.nativeEventType==='command.completed'&&/^[\w.]+(?:Error|Exception):/.test(row.summary||''))?row.summary:null;
 return [row.workbench?.error,row.errorSummary,summary].map(diagnosticText)
  .find(v=>v&&v!==row.nativeEventType&&v!==row.type&&v!=='task.failed')||'';
}
function failureDetails(box,row,final=false){
 const task=final||row.nativeEventType==='task.failed';
 const command=row.type==='COMMAND_FAILED'||row.nativeEventType==='command.completed';
 const reason=final?diagnosticText(row.summary)||diagnosticText(row.errorSummary):eventFailureReason(row,selected);
 const stage=row.executionStage||row.phase||(row.nativeEventType==='model.request.rejected'?'模型请求准入':final?'任务结束':task?'Agent 执行':command?'命令执行':row.tool?'工具调用':null);
 const items=[['发生时间',row.nativeOccurredAt||row.occurredAt||row.finishedAt],['阶段',stage],
  ['错误码',row.errorCode||row.reasonCode],['HTTP 状态',row.httpStatus],['模型',row.providerModel||row.model],
  ['请求 ID',row.requestId],['网关请求 ID',row.gatewayRequestId],['工具调用 ID',row.toolCallId],
  ['是否已发往上游',row.providerDispatched===false?'否':row.providerDispatched===true?'是':null],
  ['会话 ID',row.sessionId||row.nativeSessionId],['执行代次',row.executionEpoch],
  ['原生事件 ID',row.nativeEventId],['追踪 ID',row.traceId],['任务 ID',row.taskId||selected.taskId],
  ['运行 ID',row.runId||selected.runId]].filter(([,v])=>v!=null&&v!=='');
 if(reason){
  if(task&&/\bempty-response\b/i.test(reason)){
   box.append(text('p',/after two continuations/i.test(reason)?
    '模型响应为空，两次续写后仍未收到有效内容。':'模型响应为空，未收到有效内容。','failure-label'));
   box.append(text('p','请核对本次请求的响应正文、推理内容、工具调用和流结束标记。','muted'));
  }
  box.append(Object.assign(document.createElement('p'),{className:'failure-reason',textContent:reason}));
 }else if(row.nativeEventType!=='tool.failed'||!row.detailAssetId){
  box.append(text('p',final?'任务未记录具体停止原因，请核对下方失败回执。':
   '该事件未记录具体原因，请按事件序号和时间核对执行记录。','muted'));
 }
 if(items.length)box.append(facts(items.map(([k,v])=>[k,k==='发生时间'?date(v):v])));
 box.classList.add('failure-detail');
 return reason;
}

function renderRepairs(){
 if(!selected)return;const openErrors=expandedErrors($('repairs'));$('repairs').replaceChildren();const rows=diagnosticEvents();
 const starts=new Map();
 const callKey=row=>JSON.stringify([row.taskId||selected.taskId,row.runId||selected.runId,row.sessionId||row.workbench?.nativeSessionId,row.toolCallId,row.tool]);
 for(const row of rows)if(row.nativeEventType==='tool.started'&&row.toolCallId)starts.set(callKey(row),row);
 const gaps=new Map();
 const reasons={UNCHANGED_RESULT:'结果未变，复用已有证据',NO_NEW_EVIDENCE:'当前分支没有新增证据',UNCHANGED_SQL_ERROR:'相同 SQL 修复未生效',ITEM_NOTE:'模型记录'};
 const states={COMPLETED:'已完成',SKIPPED:'已跳过',BLOCKED:'待补充',FAILED:'技术失败'};
 for(const row of rows){
  if(!row.analysisItemReason)continue;
  const key=JSON.stringify([row.taskId,row.sessionId,row.tool,row.analysisItemReason,row.analysisItemStatus]);
  if(!gaps.has(key))gaps.set(key,{code:row.analysisItemReason,state:row.analysisItemStatus,tool:row.tool,events:[]});
  gaps.get(key).events.push(row.sequence);
 }
 const outcome=selected.outcome;
 const stopped=['FAILED','BUDGET_EXCEEDED'].includes(outcome?.status);
 const deliveryFailed=['ARCHIVE_FAILED','PARTIAL_ARCHIVE_FAILED'].includes(selected.formalArtifactDeliveryStatus);
 if(deliveryFailed){
  const box=document.createElement('article');
  box.append(text('strong','交付归档失败 · '+selected.formalArtifactDeliveryStatus,'error'));
  box.append(text('p',diagnosticText(selected.archiveError)||'未记录归档错误详情，请按任务 ID 核对归档日志和文件登记。','failure-reason'));
  box.append(facts([['任务 ID',selected.taskId],['运行 ID',selected.runId]]));
  $('repairs').append(box);
 }
 if(diagnosisHistory?.generation===detailGeneration&&diagnosisHistory.error)
  $('repairs').append(text('p','历史记录不完整，仅展示已加载的事件。'+diagnosisHistory.error,'error'));
 if(stopped){
  const box=document.createElement('article');
  box.append(text('strong',outcome.status==='BUDGET_EXCEEDED'?'任务预算耗尽':'任务停止原因','error'));
  failureDetails(box,outcome,true);
  $('repairs').append(box);
 }
 const errors=rows.filter(row=>row.nativeEventType==='task.failed'||row.nativeEventType==='model.request.rejected'||row.type==='ERROR_OCCURRED'||row.nativeEventType==='tool.failed'||row.type==='COMMAND_FAILED').filter(row=>{
  const code=String(row.workbench?.error||row.errorSummary||'').match(/\b(TASK_SEARCH_QUOTA|ANALYSIS_ITEM_BLOCKED|ANALYSIS_ITEM_SKIPPED)\b/)?.[1];
  if(!code)return true;
  const key=JSON.stringify([row.taskId,row.sessionId,row.tool,code]);
  if(!gaps.has(key))gaps.set(key,{code,tool:row.tool,events:[]});
  gaps.get(key).events.push(row.sequence);
  return false;
 });
 for(const {code,state,tool,events} of gaps.values()){
  const group=document.createElement('details');
  const reason=reasons[code]||(code==='TASK_SEARCH_QUOTA'?'本任务搜索额度已用尽，需补充来源或在额度恢复后重新查询':'分析条件不足或已有相同证据');
  group.append(text('summary',`分析项${states[state]||'受限'} · ${tool} · ${reason}（${events.length} 次）`),text('p',`${code} · 事件 #${events.join('、#')}`));
  $('repairs').append(group);
 }
  const modelErrors=failedModelReceipts(selected.modelReceipts);
 for(const row of modelErrors){
  const box=document.createElement('article');
  box.append(text('p',modelErrorDetail(row).includes('RUNTIME_TASK_STOPPED')?'任务已停止，模型请求随之中止':`模型调用失败 · ${row.providerModel||row.model||row.selectedModel||'未提供'} · ${modelErrorDetail(row)}`,'error'));
  box.append(facts([['发生时间',date(row.finishedAt||row.startedAt)],['请求 ID',row.requestId||row.operationId],
   ['上游请求 ID',row.providerRequestId],['Gateway 请求 ID',row.gatewayRequestId],['Agent 会话',row.sessionId]]));
  modelFailureDetails(box,row,row.requestId||row.operationId,openErrors);
  $('repairs').append(box);
 }
 const clineErrors=receiptRows(selected.clineModelErrors);
 for(const row of clineErrors){
  const box=document.createElement('article');
  modelFailureDetails(box,row,`event:${row.sequence}`,openErrors);
  box.append(facts([['原始错误码',row.code],['发生时间',date(row.occurredAt)],['Agent 会话',row.sessionId],['事件序号',row.sequence]]));
  $('repairs').append(box);
 }
 const history=diagnosisHistory?.generation===detailGeneration?diagnosisHistory:null;
 const recovery=selected.engineType==='OPENCODE'&&!candidate&&history&&!history.loading&&!history.error&&
  rows.length>=Number(selected.outcome?.lastEventSequence)?openCodeDiagnosis(selected,rows):null;
 const repeated=new Map();
 for(const error of errors){
  const box=document.createElement('article');
  const retry=recovery?.recovered.get(error.sequence);
  const later=recovery?.rechecked.get(error.sequence);
  const title=retry?'同项重试已恢复 · 成功回执 #'+retry:later?'同页后续检查通过 #'+later+' · 未确认原检查项恢复':'执行异常';
  box.append(text('p',title+' · 失败事件 #'+error.sequence+' · '+(error.tool||error.nativeEventType||error.type),retry||later?'muted':'error'));
  const reason=failureDetails(box,error);
  if(error.nativeEventType==='command.completed'){
   const python=String(error.command||'').includes('/opencode-python-entry.py');
   const info=[python?'Python \u5de5\u5177\u6267\u884c\u56de\u6267':'\u547d\u4ee4\u6267\u884c\u56de\u6267',error.exitCode!=null?'\u9000\u51fa\u7801 '+error.exitCode:null,
    error.durationMs!=null?'\u7528\u65f6 '+error.durationMs+' \u6beb\u79d2':null].filter(Boolean);
   box.append(text('p',info.join(' \u00b7 '),'muted'));
  }
  if(error.nativeEventType==='tool.failed'&&!$('pane-diagnosis')?.hidden){
   box.dataset.feedbackOpen=String(openErrors.has('tool-'+error.sequence));
   const start=starts.get(callKey(error));
   toolFeedback(box,start?.sequence<error.sequence?start:null,error,{failure:true});
  }
  if(candidate&&error.detailAssetId)box.append(detailButton(error.detailAssetId,'查看完整异常与对应执行'));
  const signature=error.failureDigest||reason;
  if(!signature||!error.tool){$('repairs').append(box);continue;}
  const key=JSON.stringify([error.taskId,error.sessionId,error.tool,signature]);
  const prior=repeated.get(key);
  if(!prior){
   const group=document.createElement('details');
   const label=text('summary','','muted');
   group.hidden=true;
   group.append(label);
   repeated.set(key,{group,label,count:1});
   $('repairs').append(box,group);
  }else{
   prior.group.hidden=false;
   prior.label.textContent='相同错误另有 '+(prior.count++)+' 次，展开查看调用详情';
   prior.group.append(box);
  }
 }
 const repairs=verifiedRepairs(selected);
 const reruns=!repairs.length&&recovery?recovery.reruns:[];
 for(const run of reruns)$('repairs').append(text('p',run.path+' · 源码编辑 #'+run.edit+' · 再次执行 #'+run.execution+' · 退出码 '+number(run.status)));
 for(const repair of repairs){const box=document.createElement('article');box.append(text('strong','已核验源码变更与同一命令重跑'),facts([
  ['失败回执',repair.failureEventId],['编辑回执',repair.editEventId],['重跑回执',repair.executionEventId]
 ]));
  for(const source of repair.changedSources||[])box.append(facts([['文件',source.path],['修改前 SHA-256',source.beforeSha256],['修改后 SHA-256',source.afterSha256]]));
  for(const [key,label] of [['failureStdoutAssetId','异常 stdout'],['failureStderrAssetId','异常 stderr'],['rerunStdoutAssetId','重跑输出']])
   if(repair[key])box.append(detailButton(repair[key],label));
  $('repairs').append(box);
 }
 if(selected.engineType==='OPENCODE'&&!candidate&&(diagnosisHistory?.generation!==detailGeneration||diagnosisHistory.loading||diagnosisHistory.error||rows.length<Number(selected.outcome?.lastEventSequence)))return;
 if(!stopped&&!deliveryFailed&&!gaps.size&&!errors.length&&!repairs.length&&!reruns.length&&!modelErrors.length&&!clineErrors.length)$('repairs').append(text('p','暂无已记录的异常或修复证据。'));else if(!repairs.length&&errors.some(row=>row.nativeEventType==='command.completed'||row.type==='COMMAND_FAILED'))$('repairs').append(text('p','尚未建立经核验的失败—修改—再次执行关联。'));
}
async function loadFiles(){
 if(!selected)return;const key=selected.runId+'\0'+selected.taskId,result=await request(route('/artifacts'));if(!selected||key!==selected.runId+'\0'+selected.taskId)return;
 workbench?.files(result.files||[]);
 $('files').replaceChildren();$('delivery-state').textContent='文件状态、大小与 SHA-256，来自任务资产登记。';
 if(candidate)$('delivery-state').textContent='Candidate: Native sealed inventory; preview checks SHA-256 against the local sealed file. Not registered as a formal Java delivery.';
 const files=result.files||[];
 if(!candidate&&result.dataSupplyFiles!=null)$('delivery-state').textContent=
  `供数 ${number(result.dataSupplyFiles)} 个文件 · ${number(result.dataSupplyBytes)} 字节 · 折叠挂载副本 ${number(result.duplicateAssetRegistrations)} 个`;
 const renderFile=(container,file)=>{
const item=document.createElement('article');item.className='file';const name=document.createElement('div');name.append(text('strong',file.fileName),text('small',`${file.kind} · ${file.state} · ${number(file.size)} 字节`),text('small','SHA-256 '+file.sha256));const actions=document.createElement('div');
  const view=text('button','预览');view.onclick=()=>preview(file.id,file.fileName).catch(error=>notice(error.message));const download=text('button','下载');download.onclick=()=>downloadFile(file).catch(error=>notice(error.message));actions.append(view,download);item.append(name,actions);container.append(item); };
 const priority=file=>({html:0,md:1,json:2})[/\.(html|md|json)$/i.exec(file.fileName)?.[1]?.toLowerCase()]??3;
 const fileGroups=[
  ['交付物',files.filter(file=>!['DATASET','CONTEXT','LOG'].includes(file.kind)).sort((a,b)=>priority(a)-priority(b)),true],
  ['数据输入',files.filter(file=>['DATASET','CONTEXT'].includes(file.kind)),false],
  ['内部运行日志',files.filter(file=>file.kind==='LOG'),false],
 ];
 for(const [label,entries,open] of fileGroups){
  if(!entries.length)continue;
  const group=document.createElement('details');group.open=open;
  group.append(text('summary',`${label} · ${entries.length}`));
  for(const file of entries)renderFile(group,file);
  $('files').append(group);
 }
 if(!$('files').children.length)$('files').append(text('p','尚无 Java 已登记文件。'));
}
$('refresh-files').onclick=()=>loadFiles().catch(error=>notice(error.message));
async function preview(id,name){const response=await request(route('/artifacts/')+encodeURIComponent(id)+'/content',{raw:true});$('preview-title').textContent=name;$('preview-body').replaceChildren();if(objectUrl)URL.revokeObjectURL(objectUrl);objectUrl=null;
 if(response.headers.get('Content-Type')?.startsWith('image/png')){objectUrl=URL.createObjectURL(await response.blob());const img=document.createElement('img');img.alt=name;img.src=objectUrl;$('preview-body').append(img);}else $('preview-body').append(text('pre',await response.text()));$('preview').showModal();}
async function downloadFile(file){const response=await request(route('/artifacts/')+encodeURIComponent(file.id)+'/content?download=true',{raw:true}),url=URL.createObjectURL(await response.blob()),link=document.createElement('a');link.href=url;link.download=file.fileName;link.click();setTimeout(()=>URL.revokeObjectURL(url),1000);}
$('close-preview').onclick=()=>{$('preview').close();if(objectUrl)URL.revokeObjectURL(objectUrl);objectUrl=null;};
setInterval(()=>{if(token&&!selected&&!stopBusy&&!studioLoading&&!$('list').hidden)loadList().catch(error=>notice(error.message));},15000);
if(token)authenticate().catch(error=>signOut(error.message));

function updateSelection(){
 const eligible=visibleRows.filter(canStop);$('select-all').disabled=stopBusy||eligible.length===0;$('select-all').checked=eligible.length>0&&eligible.every(row=>checkedTasks.has(taskKey(row)));$('select-all').indeterminate=checkedTasks.size>0&&!$('select-all').checked;
 $('stop-selected').disabled=stopBusy||checkedTasks.size===0;$('selection-count').textContent=checkedTasks.size?'已选择 '+checkedTasks.size+' 个本页任务':'未选择任务';
 $('stop-page').disabled=stopBusy||eligible.length===0;
}
$('select-all').onchange=event=>{checkedTasks.clear();if(event.target.checked)for(const row of visibleRows.filter(canStop))checkedTasks.set(taskKey(row),row);loadList().catch(error=>notice(error.message));};
$('stop-selected').onclick=()=>stopTasks([...checkedTasks.values()]);
$('stop-page').onclick=()=>stopTasks(visibleRows.filter(canStop));
function observeStop(row,status){
 const key=taskKey(row),entry=stopBatch?.get(key);
 if(entry&&terminalStatuses.has(status)){
  entry.state='terminal';
  stopResults.set(key,labels[status]||status);
 }
}
function renderStopBatch(){
 const rows=[...(stopBatch?.values()||[])],count=state=>rows.filter(row=>row.state===state).length;
 $('stop-result').textContent=rows.length?
  `已终止 ${count('terminal')}/${rows.length} · 停止待确认 ${count('pending')} · 请求失败 ${count('failed')}`:'';
}
function acceptStopOutcome(row,result){
 const outcome=result.outcome;
 if(!terminalStatuses.has(outcome?.status))return false;
 confirmedStops.set(taskKey(row),{
  status:outcome.status,endedAt:outcome.endedAt,stopPending:false,cancellationRequested:false,
  executionControl:outcome.executionControl,modelRecoveryState:null,lastError:outcome.reasonCode,
  currentAction:labels[outcome.status]||outcome.status,...(result.name?{name:result.name}:{}),
  ...(result.engineType?{engineType:result.engineType}:{}),
  ...(['FAILED','PARTIAL','BUDGET_EXCEEDED'].includes(outcome.status)?{failureSummary:outcome.summary}:{}),
 });
 observeStop(row,outcome.status);
 return true;
}
async function refreshPendingStops(){
 if(stopBusy||checkingStops||!token||candidate)return;
 const account=token,batch=stopBatch;
 const pending=new Map([...(batch?.values()||[])].filter(row=>row.state==='pending').map(row=>[taskKey(row),row]));
 if(!selected)for(const row of visibleRows)if(canStop(row)&&stopPending(row))pending.set(taskKey(row),row);
 if(!pending.size)return;
 checkingStops=true;
 let changed=false;
 try{
  const rows=[...pending.values()];
  for(let i=0;i<rows.length&&token===account&&batch===stopBatch;i+=4){
   await Promise.allSettled(rows.slice(i,i+4).map(async row=>{
    const result=await request(root+'/tasks/'+encodeURIComponent(row.runId)+'/'+encodeURIComponent(row.taskId));
    if(token===account&&batch===stopBatch&&acceptStopOutcome(row,result))changed=true;
   }));
  }
  if(changed&&token===account&&batch===stopBatch){
   if(!selected)renderListRows();
   else renderStopBatch();
  }
 }finally{checkingStops=false;}
}
const stopDialog=$('stop-confirm');
let pendingStop=null;
function dismissStop(){
 pendingStop=null;
 stopDialog.close();
 $('stop-targets').replaceChildren();
}
stopDialog.oncancel=event=>{event.preventDefault();dismissStop();};
$('stop-dismiss').onclick=dismissStop;
function stopTasks(rows){
 if(stopBusy||candidate||!rows.length||stopDialog.open)return;
 $('stop-title').textContent=rows.length===1?'确认停止此任务？':'确认停止这 '+rows.length+' 个任务？';
 $('stop-targets').replaceChildren(...rows.map(row=>{
  const item=document.createElement('li');
  const name=taskTitle(row.name||row.taskId);
  item.append(text('strong',name),text('code','ID · '+row.taskId.slice(-12)));
  item.title=name+' · '+row.taskId;
  return item;
 }));
 pendingStop={account:token,rows:rows.map(row=>({...row}))};
 stopDialog.showModal();
 $('stop-targets').scrollTop=0;
}
$('stop-accept').onclick=async()=>{
 const pending=pendingStop;
 if(!pending||!stopDialog.open)return;
 dismissStop();
 if(stopBusy||candidate||!token||pending.account!==token)return;
 const {rows}=pending;
 const accountToken=token;stopBusy=true;updateSelection();let index=0;
 stopBatch=new Map(rows.map(row=>[taskKey(row),{...row,state:'submitting'}]));
 const batch=stopBatch;renderStopBatch();
 try{
  await Promise.all(Array.from({length:Math.min(2,rows.length)},async()=>{
   while(index<rows.length&&token&&token===accountToken){const row=rows[index++];
    const key=taskKey(row);
    try{
     const result=await request(root+'/tasks/'+encodeURIComponent(row.runId)+'/'+encodeURIComponent(row.taskId)+'/cancel',{body:{}});
     if(token!==accountToken||batch!==stopBatch)return;
     batch.get(key).state='pending';
     stopResults.set(key,'停止待确认，可重试');
     acceptStopOutcome(row,result);
     checkedTasks.delete(key);
    }catch(error){if(token!==accountToken||batch!==stopBatch)return;batch.get(key).state='failed';stopResults.set(key,error.message);}
    renderStopBatch();
   }
  }));
 }finally{stopBusy=false;updateSelection();if(token&&token===accountToken){if(!selected)renderListRows();try{if(selected)await loadDetail();else await loadList();}catch(error){notice(error.message);}renderStopBatch();}}
}
setInterval(()=>void refreshPendingStops(),3000);
document.addEventListener('visibilitychange',()=>{if(!document.hidden)void refreshPendingStops();});
