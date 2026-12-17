import {terminalSqlTask} from './sqlStudioState';
const titles={AUTHORIZE:'正在确认授权数据源',LIST_ASSETS:'正在检索数据库目录',LIST_NAMESPACES:'正在检索命名空间',SEARCH:'正在检索表目录',DESCRIBE:'正在分析表结构',MODEL:'正在分析元数据',ASSEMBLE:'正在整理分析结果'};
const reasonLabels={INVALID_METADATA_ARGUMENTS:'元数据参数需修正',AUTHORIZATION_DENIED:'元数据访问未获授权',METADATA_UNAVAILABLE:'元数据索引不可用，需要刷新',SNAPSHOT_CONFLICT:'结构或授权范围已变化',MODEL_REQUEST_TIMEOUT:'模型请求超时',METADATA_TOOL_TIMEOUT:'元数据工具超时',TASK_DEADLINE_EXCEEDED:'任务总截止时间已到',CANCELLED:'任务已取消'};
Object.assign(reasonLabels,{OUTPUT_JSON_INVALID:'模型返回格式损坏',OUTPUT_JSON_TRUNCATED:'模型结果未完整返回',OUTPUT_TOKEN_LIMIT:'模型输出达到 Token 上限',OUTPUT_SCHEMA_MISMATCH:'模型结果结构不符合当前任务要求',OUTPUT_EVIDENCE_VALIDATION_FAILED:'结果引用未通过元数据证据校验',OUTPUT_EMPTY:'模型没有返回可用内容',OUTPUT_FENCE_INVALID:'模型代码块未完整结束'});
export function sqlTaskStatus(task={}){
  task ||= {};
  const state=task.canonicalState;
  return ({SUCCEEDED:'SUCCESS',PARTIAL:'PARTIAL',CANCELLED:'CANCELLED',FAILED:'FAILED',REJECTED:'REJECTED',BUDGET_EXCEEDED:task.status==='TIME_BUDGET_EXHAUSTED'?'TIME_BUDGET_EXHAUSTED':'MODEL_BUDGET_EXHAUSTED',TIMED_OUT:'TIME_BUDGET_EXHAUSTED',REPAIRING:'RETRYING',RETRY_WAIT:'RETRYING'})[state]
    || (['CREATED','QUEUED','PLANNING','EXECUTING','VERIFYING','REPAIRING','RETRY_WAIT','CANCEL_REQUESTED','WAIT_MODEL','WAIT_TOOL','RUNNING'].includes(state)&&['FAILED','SUCCESS','PARTIAL'].includes(task.status)?'RUNNING':task.status);
}
export function sqlCodingMetadataProgress(result,pending='',started=0,now=Date.now()){
  const base=sqlMetadataProgress([],result?.task,pending,started,now);
  const audit=result?.metadataExploration?.codingExploration || {},operations=audit.operations || [];
  const phases=[['FINDING_TABLES','发现相关表与字段'],['CONFIRMING_FIELDS','推导表关联关系'],['GENERATING_SQL','生成 SQL'],['VALIDATING_SQL','验证 SQL 结构']];
  const related=new Set(['LIST_COLUMNS','GET_REFERENCES','DESCRIBE_TABLE','GET_TABLE_DDL','DESCRIBE','GET_TABLE_SCHEMA','LINEAGE','FIND_RELATED_TABLES','GET_TABLE_RELATIONSHIPS','VERIFY_LIVE_SCHEMA']);
  const tables=new Set(operations.flatMap(op=>op.candidateRefs || [])),paths=new Set(operations.flatMap(op=>op.confirmedPathRefs || []));
  let current=0;
  for(const event of [...(result?.events || [])].sort((a,b)=>Number(a.sequence||0)-Number(b.sequence||0))){
    let value=event.payload;try{if(typeof value==='string')value=JSON.parse(value);}catch{continue;}
    const index=phases.findIndex(([id])=>id===value?.sqlProgressPhase);if(index>=0)current=index;
  }
  const successful=base.terminal&&['SUCCESS','PARTIAL','PARTIAL_SUCCESS'].includes(base.status);
  const evidenceOnly=result?.metadataExploration?.fieldValidation==='NOT_APPLICABLE';
  const groups=phases.map(([id,title],index)=>{
    const rows=operations.filter(op=>id==='VALIDATING_SQL'?['workspace_validate','workspace_propose'].includes(op.tool)
      :id==='CONFIRMING_FIELDS'?related.has(op.operation):id==='FINDING_TABLES'?op.tool==='workspace_metadata'&&!related.has(op.operation):false);
    return {id,title,detail:index===0?`已发现 ${tables.size} 个候选对象`:index===1?`已确认 ${paths.size} 条约束路径；候选关系在证据中说明`:'',
      state:successful?(evidenceOnly&&index>=2?'SKIPPED':'COMPLETED'):base.running?(index===current?'RUNNING':index<current?'COMPLETED':'PENDING')
        :base.terminal&&index===current?(base.status==='CANCELLED'?'CANCELLED':'FAILED'):base.terminal?'STOPPED':rows.length?'COMPLETED':'PENDING',
      count:rows.length,elapsedMs:rows.reduce((n,op)=>n+Number(op.durationMs||0),0),
      operations:rows.map(op=>({id:op.operationId,state:op.status,elapsedMs:Number(op.durationMs||0),reused:op.reusedEvidence===true,
        reason:op.sourceReadCount?`按需回源 ${op.sourceReadCount} 次`:op.category || ''}))};
  });
  return {...base,title:base.running?groups[current].title:base.title,metadataGroups:groups,
    diagnostics:{sourceReadCount:operations.reduce((n,op)=>n+Number(op.sourceReadCount||0),0),cacheHits:audit.reusedMetadataCalls||0}};
}
export function sqlMetadataProgress(events=[],task={},pending='',started=0,now=Date.now()){
  task ||= {};events ||= [];
  const operations=new Map();
  for(const event of events){let value=event.payload??event;try{if(typeof value==='string')value=JSON.parse(value);}catch{continue;}
    const meta=value.payload?.metadata||value.metadata||value;
    if(meta.eventKind!=='SQL_METADATA_EXPLORATION'||!meta.operationId)continue;
    const attempt=value.runId || event.attemptId || event.runId || '';
    const id=attempt?`${attempt}:${meta.operationId}`:meta.operationId;
    operations.set(id,{id,operation:meta.operation,title:titles[meta.operation]||'正在读取元数据',
      state:meta.eventState,elapsedMs:Number(meta.elapsedMs)||0,reused:meta.reused===true,reason:reasonLabels[meta.reasonCode]||meta.reasonCode||''});
  }
  const status=sqlTaskStatus(task)||'IDLE',terminal=terminalSqlTask(status)&&!pending;
  const running=Boolean(pending||task.taskId&&!terminal),groups=new Map();
  for(const operation of operations.values()){
    if(!groups.has(operation.operation))groups.set(operation.operation,{id:operation.operation,title:operation.title,operations:[],elapsedMs:0,count:0});
    const group=groups.get(operation.operation);group.operations.push(operation);group.elapsedMs+=operation.elapsedMs;group.count++;
  }
  const metadataGroups=[...groups.values()].map(group=>({...group,state:group.operations.some(o=>o.state==='RUNNING')&&!terminal?'RUNNING':group.operations.some(o=>o.state==='FAILED')?'FAILED':status==='CANCELLED'?'CANCELLED':group.operations.some(o=>o.state==='RUNNING')?'STOPPED':'COMPLETED'}));
  const current=[...operations.values()].findLast(o=>o.state==='RUNNING');
  const beginnings=[Date.parse(task.createTime||''),started,...events.map(event=>Date.parse(event.createTime||''))].filter(value=>Number.isFinite(value)&&value>0);
  const taskStart=Date.parse(task.startedAt||task.createTime||'');
  const beginning=pending&&started?started:Number.isFinite(taskStart)&&taskStart>0?taskStart:beginnings.length?Math.min(...beginnings):0,end=terminal?Date.parse(task.finishedAt||task.updateTime||'')||now:now;
  const elapsed=beginning?Math.max(0,Math.floor((end-beginning)/1000)):0;
  return {status,running,terminal,metadataGroups,steps:[],elapsed,elapsedLabel:`${Math.floor(elapsed/60).toString().padStart(2,'0')}:${(elapsed%60).toString().padStart(2,'0')}`,
    title:pending?'正在提交数据库探索请求':running?current?.title||'正在等待后端事件':({SUCCESS:'分析已完成',PARTIAL:'分析部分完成',PARTIAL_SUCCESS:'分析部分完成',CANCELLED:'任务已取消',FAILED:'分析失败',REJECTED:'任务未获授权',MODEL_BUDGET_EXHAUSTED:'模型预算已用尽',TIME_BUDGET_EXHAUSTED:'任务已超时',TIMEOUT_CANCELLED:'任务超时取消',KILLED:'任务已取消',DLQ:'分析失败',EMPTY:'未生成有效结果',NO_PRESENTABLE_RESULT:'未生成可展示结果'})[status]||'准备就绪',
    detail:terminal?status==='SUCCESS'?'元数据分析已完成；未执行业务 SQL。':[...operations.values()].findLast(o=>o.reason)?.reason||task.errorMessage||'元数据分析已结束；未执行业务 SQL。':current?.title||'发送问题后查看真实检索和模型执行进展。'};
}
