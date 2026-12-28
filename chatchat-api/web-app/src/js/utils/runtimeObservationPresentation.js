import {splitThinkBlocks} from './thinkBlocks.js';

function upper(value) {
  return String(value || "").trim().toUpperCase();
}

function objectValue(value) {
  return value && typeof value === "object" && !Array.isArray(value) ? value : {};
}

function workerReceipt(metadata){return {...objectValue(metadata.payload),...objectValue(metadata.workerActivity)};}
function eventMetadata(event){let p=event.payload||{};try{if(typeof p==='string')p=JSON.parse(p);}catch{return {}; }return objectValue(objectValue(p.payload||p).metadata);}

export const BUSINESS_STEPS = ['需求理解', '计划生成', '数据探索', '数据分析', '结果交付'];
export const REVIEW_STAGES = ['UNDERSTAND', 'PLAN', 'EXPLORE', 'ANALYZE', 'DELIVER'];

const INTERACTION_READERS = {
  INFORMATION: card => ({
    type: 'INFORMATION',
    title: card.title,
    description: typeof card.description === 'string' ? card.description : '',
    items: (Array.isArray(card.items) ? card.items : []).slice(0, 12)
      .filter(item => typeof item?.label === 'string')
      .map(item => ({label: item.label, description: typeof item.description === 'string' ? item.description : ''})),
    expectedDeliverables: (Array.isArray(card.expectedDeliverables) ? card.expectedDeliverables : [])
      .slice(0, 12).filter(item => typeof item === 'string')
  }),
  TEXT_INPUT: card => typeof card.interactionId === 'string' && card.revision === 1
    && ['OPEN', 'RESPONDED', 'APPLIED'].includes(card.state) ? {
      type: 'TEXT_INPUT', title: card.title, description: typeof card.description === 'string' ? card.description : '',
      interactionId: card.interactionId, revision: card.revision, state: card.state
    } : null
};

const QUERY_PREVIEW_LIMIT = 10;

function queryPreview(result) {
  const rows = (result.rows || []).slice(0, QUERY_PREVIEW_LIMIT);
  let excerptLinesRemaining = QUERY_PREVIEW_LIMIT;
  let truncated = result.truncated || (result.rows || []).length > rows.length;
  const sources = (result.sources || []).slice(0, QUERY_PREVIEW_LIMIT).map(source => {
    const lines = (typeof source.excerpt === 'string' ? source.excerpt : '').split(/\r\n|[\r\n\f\u2028\u2029]/)
      .map(line => line.trim())
      .filter(line => /[^\s\u200B\uFEFF]/.test(line));
    const preview = lines.slice(0, excerptLinesRemaining);
    excerptLinesRemaining -= preview.length;
    truncated ||= lines.length > preview.length;
    return {...source, excerpt: preview.join('\n')};
  });
  return {...result, rows, sources,
    truncated: truncated || (result.sources || []).length > sources.length};
}

export function stageReviewCards(steps = [], attemptId = '', question = '') {
  const cards = new Map();
  const receipts = steps.filter(step => step.stageReview)
    .sort((left, right) => (left.order ?? left.sequence ?? 0) - (right.order ?? right.sequence ?? 0));
  for (const step of receipts) {
    const review = step.stageReview;
    if (!review || !REVIEW_STAGES.includes(review.stage) || (attemptId && review.attemptId !== attemptId)) continue;
    if (!cards.has(review.stage)) {
      cards.set(review.stage, {stage: review.stage, title: BUSINESS_STEPS[REVIEW_STAGES.indexOf(review.stage)],
        fragments: new Map(), queryResults: new Map(), interactions: new Map(), state: '', attemptId: review.attemptId,
        order: step.order ?? step.sequence ?? 0,
        occurredAt: step.timestamp || step.createTime, reviewAt: 0});
    }
    const card = cards.get(review.stage);
    const section = review.section ?? '';
    const interaction = review.interaction;
    if (interaction?.schemaVersion === '1.0' && typeof interaction.title === 'string'
        && Object.hasOwn(INTERACTION_READERS, interaction.type)) {
      const rendered = INTERACTION_READERS[interaction.type](interaction);
      if (rendered) {
        if (!card.fragments.has(section)) card.fragments.set(section, new Map());
        card.interactions.set(section, {card: rendered, occurredAt: moment(step.timestamp || step.createTime)});
      }
    }
    if (review.queryResult) {
      if (!card.fragments.has(section)) card.fragments.set(section, new Map());
      card.queryResults.set(section, queryPreview(review.queryResult));
    }
    if (review.text != null) {
      if (!card.fragments.has(section)) card.fragments.set(section, new Map());
      card.fragments.get(section).set(review.index, review.text);
    }
    if (review.state) {
      card.state = review.state;
      card.reviewAt ||= moment(step.timestamp || step.createTime);
    }
  }
  return [...cards.values()].map(({fragments, queryResults, interactions, ...card}) => {
    const sections = [...fragments].map(([key, fragment]) => ({
      key,
      text: [...fragment].sort((a, b) => a[0] - b[0]).map(([, text]) => text).join(''),
      queryResult: queryResults.get(key),
      interaction: interactions.get(key)?.card
    }));
    if (card.stage === 'UNDERSTAND' && sections[0]?.text.startsWith('**理解的目标**')) {
      sections[0].text = question ? '本轮要处理的问题\n' + question : '本轮问题已记录。';
    }
    const openInteractions = [...interactions.values()].filter(interaction => interaction.card.state === 'OPEN');
    return {...card, sections, interactionOpen: openInteractions.length > 0,
      interactionOpenedAt: openInteractions.find(interaction => interaction.occurredAt)?.occurredAt || 0,
      text: sections.map(section => section.text).join('\n\n')};
  });
}
const STOPPED = new Set(['error', 'cancelled', 'timeout', 'empty']);
const WORKFLOW_NODES = {
  INTERPRETATION: [1, '解释计划'], CATALOG_SELECTION: [2, '选择授权目录'],
  PARAMETER_BINDING: [2, '绑定模板参数'], WORKFLOW_ASSEMBLY: [2, '组装工作流'],
  DATA_ACQUISITION: [2, '获取数据'], DATA_ANALYSIS: [3, '分析数据']
};
const PLANNING_NODES = {
  INTERPRETATION: ['正在理解需求并生成解释计划', '解释计划已生成', '解释计划未完成'],
  CATALOG_SELECTION: ['正在选择授权目录', '授权目录已选定', '授权目录选择未完成'],
  PARAMETER_BINDING: ['正在绑定模板参数', '模板参数已绑定', '模板参数绑定未完成'],
  WORKFLOW_ASSEMBLY: ['正在组装工作流', '工作流已组装', '工作流组装未完成'],
};
const PLANNING_MILESTONES = {
  MODEL_REQUEST_STARTED: '已发起模型请求，等待响应',
  MODEL_REQUEST_COMPLETED: '已收到模型响应，继续整理计划',
  TOOL_STARTED: '正在读取计划所需资料',
  TOOL_COMPLETED: '已读取计划所需资料',
  FILE_CHANGED: '已更新计划草稿',
  ARTIFACT_SEALED: '计划成果已封存，等待上传',
  ARTIFACT_UPLOADED: '计划成果已上传，等待运行时验收',
};
function planningProgress(metadata, worker) {
  const node = metadata.nodeType;
  if (!Object.hasOwn(PLANNING_NODES,node)) return null;
  if (metadata.eventKind === 'WORKFLOW_NODE') {
    const status = businessState(metadata.eventState);
    const labels = PLANNING_NODES[node];
    const title = status === 'partial' ? '已记录已知参数，仍有参数待补充'
      : labels[status === 'done' ? 1 : STOPPED.has(status) ? 2 : 0];
    return {title, status, timelineState:status, timelineId:`node:${node}`};
  }
  if (metadata.eventKind !== 'CODING_TRACE') return null;
  const failedRead = worker.normalizedType === 'ERROR_OCCURRED' && ['read_files', 'search_codebase'].includes(worker.tool);
  const type = failedRead ? 'TOOL_COMPLETED' : worker.normalizedType;
  if (Object.hasOwn(PLANNING_MILESTONES,type)) {
    const started = ['MODEL_REQUEST_STARTED', 'TOOL_STARTED'].includes(type);
    const operation = type.startsWith('MODEL_') ? worker.requestId || worker.operationId
      : type.startsWith('TOOL_') ? worker.toolCallId || worker.operationId : '';
    const failed = failedRead || (!started && (worker.errorCode || STOPPED.has(businessState(worker.status))));
    return {title:failed ? (type.startsWith('MODEL_') ? '模型请求未完成' : '计划资料读取未完成') : PLANNING_MILESTONES[type],
      status:'active',checkpoint:true,timelineState:failed?'error':started?'active':'done',
      timelineId:operation ? `${node}:${metadata.taskId || worker.sessionId || ''}:${type.startsWith('MODEL_')?'model':'tool'}:${operation}` : ''};
  }
  if (type === 'NODE_STRUCTURE_CHECK') {
    const validation = upper(worker.validationState);
    if (validation === 'PASSED') return {title:'计划成果结构校验通过',status:'active',checkpoint:true,timelineState:'done'};
    if (validation === 'FAILED' && worker.terminal !== true)
      return {title:'正在修复计划成果结构',status:'retrying',checkpoint:true};
    return {title:'计划成果结构校验未通过',status:'active',checkpoint:true};
  }
  if (worker.stage === 'WAITING_MODEL') return {title:'模型暂不可用，正在等待恢复',status:'waiting',checkpoint:true};
  if (worker.stage === 'RECOVERING_MODEL') return {title:'正在恢复模型请求',status:'active',checkpoint:true};
  return null;
}
function systemProgress(metadata) {
  const kind=upper(metadata.eventKind), worker=workerReceipt(metadata);
  const planning=planningProgress(metadata,worker);
  if (planning) return {phase: metadata.reviewStage === 'UNDERSTAND' ? 0 : 1, ...planning};
  const node=Object.hasOwn(WORKFLOW_NODES,metadata.nodeType)?WORKFLOW_NODES[metadata.nodeType]:null;
  if (kind==='WORKFLOW_NODE' && node) {
    return { phase:node[0], title:node[1], status:businessState(metadata.eventState) };
  }
  if (kind==='CLINE_DISCOVERY_SEARCH_TERMS' && metadata.retrievalPurpose==='KNOWLEDGE') {
    const status=businessState(metadata.eventState);
    const title=status==='done' ? '已提炼知识检索词'
      : STOPPED.has(status) ? '知识检索词提炼未完成' : '正在提炼知识检索词';
    return {phase:2,title,status};
  }
  if (kind==='CODING_INPUT_PREPARING') return { phase:2, title:'正在准备分析快照', status:'active' };
  if (kind==='CODING_TASK_SUBMITTED') return { phase:3, title:'分析任务已提交', status:'active' };
  if (kind!=='CODING_TRACE') return null;
  const exploring = metadata.nodeType === 'DATA_EXPLORATION';
  if (worker.normalizedType==='NODE_STRUCTURE_CHECK') {
    const state=upper(worker.validationState || worker.status);
    if (state==='FAILED' && !worker.terminal) return { phase:exploring ? 2 : 3, title:'正在修复成果结构', status:'retrying' };
    if (state==='FAILED' || state==='PLATFORM_ERROR') return { phase:exploring ? 2 : 3, title:'成果结构校验失败', status:'error' };
    if (state==='PASSED') return { phase:exploring ? 2 : 4, title:exploring ? '取数提案已通过结构校验' : '成果结构校验通过，等待归档', status:'active' };
  }
  if (worker.normalizedType==='ARTIFACT_SEALED') return { phase:exploring ? 2 : 4, title:exploring ? '取数提案已封存' : '成果已封存，等待上传', status:'active' };
  if (worker.normalizedType==='ARTIFACT_UPLOADED') return { phase:exploring ? 2 : 4, title:exploring ? '取数提案待校验' : '成果已上传，等待运行时验收', status:'active' };
  return null;
}
function businessState(state) {
  const value = upper(state);
  if (['TIMEOUT', 'TIMED_OUT', 'TIMEOUT_CANCELLED', 'TIME_BUDGET_EXHAUSTED', 'DEADLINE_EXCEEDED'].includes(value)) return 'timeout';
  if (['CANCELLED', 'CANCELED', 'KILLED'].includes(value)) return 'cancelled';
  if (['FAILED', 'ERROR', 'REJECTED', 'DLQ', 'MODEL_BUDGET_EXHAUSTED'].includes(value)) return 'error';
  if (['EMPTY', 'NO_PRESENTABLE_RESULT', 'INPUT_REQUIRED', 'NEEDS_CLARIFICATION'].includes(value)) return 'empty';
  if (['SUCCESS', 'SUCCEEDED', 'COMPLETED', 'DONE', 'VALIDATED', 'PASSED', 'APPLIED'].includes(value)) return 'done';
  if (['PARTIAL', 'PARTIAL_SUCCESS', 'PARTIAL_RESULT'].includes(value)) return 'partial';
  if (['WAIT_CONFIRMATION', 'WAITING_CONFIRMATION', 'WAITING'].includes(value)) return 'waiting';
  return 'active';
}
function businessReason(value, state) {
  const original=String(value || '').split('\n')[0].slice(0, 180);
  let reason = original
    .replace(/(?:Runtime OS|Cline|Python)/gi, '执行服务')
    .replace(/\b[A-Z][A-Z0-9]*(?:_[A-Z0-9]+)+\b/g, '执行异常');
  if (/[A-Za-z]{3}/.test(original) && !/[\u3400-\u9fff]/.test(original)) reason = '';
  return reason || ({ error: '执行失败，请查看任务结果或联系管理员排查。', cancelled: '任务已取消。',
    timeout: '执行超时，未取得完整结果。', empty: '缺少必要输入或未取得有效结果。' }[state] || '');
}

export function userFacingTaskError(value) {
  const text=publicPlanningError(value);
  if(!text)return '';
  if(text.includes('CODING_RECONCILIATION_REQUIRED'))return '执行结果正在核对中，已保留原操作记录；确认前不会重复执行。';
  return businessReason(text,'error');
}
export function publicPlanningError(value) {
  return String(value||'')
    .replace(/本次运行未取得可执行的\s*(?:Cline|OpenCode|执行服务)\s*计划。请查看任务运行记录。/gi,'本次运行未取得可执行的计划。请查看任务运行记录。')
    .replace(/\bOpenCode(?= 会话检查点不可用)/gi,'Agent')
    .replace(/(?:Cline|OpenCode) 规划达到(预算|时间)上限，任务已停止。/gi,'计划生成达到$1上限，任务已停止。')
    .replace(/(?:Cline|OpenCode) 提交的执行计划未通过校验。/gi,'执行计划未通过校验。');
}

export function agentDisplayLabel(value) {
  return String(value ?? '').replace(/\bOpenCode\b/gi, 'Agent');
}
function moment(value) {
  if (typeof value === 'number') return Number.isFinite(value) ? value : 0;
  const parsed = Date.parse(value || ''); return Number.isFinite(parsed) ? parsed : 0;
}
const OPERATION_LABELS = {
  MODEL: ['等待分析响应', '本轮分析响应已返回'], DATA: ['正在获取授权数据', '数据操作已完成'],
  PROGRAM: ['正在准备分析', '分析准备完成'], EXECUTION: ['分析计算正在执行', '分析计算已结束'],
  CODE_CHECK: ['正在检查分析设置', '分析设置检查完成'],
  VALIDATION: ['正在校验结果产物', '结果校验操作已结束'], PLAN: ['正在生成执行计划', '执行计划已生成'],
  KNOWLEDGE: ['正在检索与阅读授权文档', '文档探索已完成'],
  NEWS: ['正在查询与阅读财经新闻', '新闻探索已完成'],
  MARKET: ['正在获取金融行情与指标', '金融数据探索已完成'],
  TOOL: ['原生工具正在执行', '原生工具已返回']
};
function executionActivity(event, runtime, metadata) {
  const worker = workerReceipt(metadata);
  const kind = upper(metadata.eventKind), type = upper(event.type), codingType = upper(metadata.codingEventType);
  const workerType = upper(worker.type), stage = upper(metadata.stage || runtime.stage);
  let category, state, identity, phase;
  const status = metadata.eventState || runtime.status || event.status;
  const observedAt = moment(metadata.observedAt || worker.nativeOccurredAt || worker.timestamp || metadata.occurredAt || event.createTime || event.timestamp);
  const planning = planningProgress(metadata,worker);
  const owner = planning ? event.attemptId || metadata.attemptId || 'planning'
    : metadata.taskId || event.runId || event.attemptId || 'task';
  const operation = metadata.operationId || worker.operationId;
  const nativeType=upper(worker.normalizedType);
  if (planning) {
    category='PLAN'; phase=metadata.reviewStage === 'UNDERSTAND' ? 0 : 1; identity=metadata.nodeType; state=planning.status;
  } else if (kind==='CLINE_DISCOVERY_SEARCH_TERMS' && metadata.retrievalPurpose==='KNOWLEDGE') {
    category='KNOWLEDGE'; phase=2; identity='search-terms:'+metadata.stepId; state=businessState(status);
  } else if(kind==='CODING_TRACE' && nativeType){
    const failed=nativeType==='ERROR_OCCURRED'||['FAILED','ERROR','REJECTED'].includes(upper(worker.status));
    if(nativeType.startsWith('MODEL_REQUEST_') || nativeType==='ERROR_OCCURRED' && worker.requestId && !worker.toolCallId){
      category='MODEL';phase=3;identity=worker.requestId||operation;
      state=failed?'error':nativeType==='MODEL_REQUEST_COMPLETED'?'done':'active';
    }else if(worker.toolCallId){
      const tool=worker.tool;
      category=['read_files','search_codebase'].includes(tool)?'DATA':['editor','apply_patch'].includes(tool)?'PROGRAM':'TOOL';
      phase=category==='DATA'&&metadata.nodeType!=='DATA_ANALYSIS'?2:3;identity=worker.toolCallId;
      state=failed?'error':nativeType==='TOOL_STARTED'?'active':'done';
    }else if(operation && (nativeType.startsWith('COMMAND_')||nativeType==='ERROR_OCCURRED')){
      category='EXECUTION';phase=3;identity=operation;state=failed?'error':nativeType==='COMMAND_COMPLETED'?'done':'active';
    }else return null;
  }else if (kind === 'ANALYSIS_OPERATION') {
    category = 'EXECUTION'; phase = 3; identity = operation;
    state = metadata.executorStopped ? businessState(status) : metadata.executorConfirmed ? 'active' : 'waiting';
    if (metadata.executorStopped && state === 'active') state = 'waiting';
  } else if (kind === 'CODING_TRACE') {
    phase = 3;
    if(workerType==='PLAN_READY') {
      category='PLAN';phase=1;identity=`initial-plan:${worker.modelCall}`;state='done';
    } else if (workerType.startsWith('MODEL_') && Number(worker.modelCall) > 0) {
      phase = Number(worker.modelCall) === 1 ? 1 : 3;
      category = 'MODEL'; identity = `model:${worker.modelCall}`;
      if (['MODEL_USAGE','MODEL_TIMING'].includes(workerType)) state = null;
      else state = workerType === 'MODEL_RESOLVED' ? 'done' : ['MODEL_FAILED','MODEL_RESPONSE_REJECTED'].includes(workerType) ? 'error'
        : operation && worker.admissionPending !== true ? 'active' : 'waiting';
    } else if (workerType === 'CODE_READY' || codingType === 'CODE_COMMITTED') {
      category = 'PROGRAM'; identity = `program:${worker.scriptVersion || worker.codeSha256 || operation || metadata.eventId || event.eventId}`; state = 'done';
    } else if (['EXECUTION_STARTED','EXECUTION_FINISHED'].includes(codingType)) {
      category = 'EXECUTION'; identity = operation || metadata.stepId;
      state = codingType === 'EXECUTION_STARTED' ? 'active' : businessState(status);
      if (codingType === 'EXECUTION_FINISHED' && state === 'active') state = 'waiting';
    } else if (codingType === 'VALIDATION_RECORDED') {
      category = 'VALIDATION'; phase = 4; identity = operation || metadata.stepId;
      state = businessState(worker.validationStatus || status);
    } else if (['TOOL_STARTED','TOOL_FINISHED'].includes(workerType)) {
      const tool = worker.tool;
      // A proposed calculation is not execution-node confirmation. Its actual running/stop receipts are separate.
      if (tool === 'python_execute') return null;
      category = String(tool || '').startsWith('knowledge_') ? 'KNOWLEDGE' : String(tool||'').startsWith('news_')?'NEWS':String(tool||'').startsWith('market_')?'MARKET':{data_request:'DATA',metadata_read:'DATA',workspace_read:'DATA',input_read:'DATA',skill_read:'PLAN',
        sql_validate:'CODE_CHECK',workspace_propose:'PROGRAM',artifact_read:'VALIDATION',report_submit:'VALIDATION'}[tool];
      if (!category) return null;
      phase = {DATA:2,PLAN:1,CODE_CHECK:3,PROGRAM:3,VALIDATION:4,KNOWLEDGE:2,NEWS:2,MARKET:2}[category];
      identity = ['KNOWLEDGE','NEWS','MARKET'].includes(category) ? `${category.toLowerCase()}-exploration` : worker.toolCallId || operation;
      state = workerType === 'TOOL_STARTED' ? 'active' : businessState(worker.status || status);
    } else return null;
  } else if (['PROBLEM_ANALYSIS_PLAN','TASK_CLASSIFICATION'].includes(stage)) {
    category = 'PLAN'; phase = 1; identity = stage; state = businessState(status);
  } else if (kind === 'MODEL_INFERENCE') {
    category = 'MODEL'; phase = 1; identity = `response:${metadata.modelPhase || 'analysis'}:${metadata.stepId || 'run'}`;state = businessState(status);
  } else if (['TOOL_CALL','TOOL_RESULT','TOOL_STARTED','TOOL_COMPLETED','TOOL_FAILED','TOOL_CALL_STARTED','TOOL_CALL_COMPLETED'].includes(type)) {
    category = 'DATA'; phase = 2;
    identity = operation || metadata.toolCallId || (['TOOL_RESULT','TOOL_COMPLETED','TOOL_CALL_COMPLETED','TOOL_FAILED'].includes(type) ? event.parentEventId : event.eventId);
    state = type === 'TOOL_FAILED' || runtime.success === false ? 'error'
      : ['TOOL_RESULT','TOOL_COMPLETED','TOOL_CALL_COMPLETED'].includes(type) ? 'done' : 'active';
  } else return null;
  if (!identity) return null;
  if (metadata.nodeType === 'DATA_EXPLORATION') phase = 2;
  return { id: `${owner}:${category}:${identity}`, operationId: operation || String(identity), kind: category, phase, state,
    observedAt, startedAt: planning ? 0 : moment(worker.startedAt), finishedAt: planning ? 0 : moment(worker.finishedAt),
    durationMs: !planning && typeof worker.durationMs === 'number' ? worker.durationMs : null,
    ...(planning ? {planning} : {}),
    sequence: Number(event.sequence || event.order || metadata.sequence || 0),
    sourceEventId: event.eventId || metadata.eventId || '', timeBasis: metadata.timeBasis || 'EVENT_TIME',
    ...(workerType==='PLAN_READY' && typeof worker.planText==='string'?{summary:worker.planText.slice(0,512)}:{}),
    retryAttempt: Number(worker.repairAttempt || worker.repairAttempts || 0),
    reason: STOPPED.has(state) ? businessReason(metadata.publicReason || metadata.errorMessage || worker.reason, state) : '' };
}

/** A stateless display projection. Never changes events, scheduling or execution state. */
export function businessEventPresentation(event = {}) {
  if (Object.prototype.hasOwnProperty.call(event, 'businessProgress')) return event.businessProgress;
  let payload = event.payload || {};
  try { if (typeof payload === 'string') payload = JSON.parse(payload); } catch { payload = {}; }
  const runtime = objectValue(payload.payload || payload);
  const metadata = objectValue(runtime.metadata);
  const type = upper(event.type);
  const kind = upper(metadata.eventKind || runtime.eventKind);
  const stage = upper(metadata.stage || runtime.stage);
  const codingType = upper(metadata.codingEventType || runtime.codingEventType);
  const reasonCode = upper(metadata.reasonCode || runtime.reasonCode || event.errorCode);
  const state = businessState(['DEADLINE_EXCEEDED', 'TIME_BUDGET_EXHAUSTED'].includes(reasonCode) ? reasonCode
    : metadata.eventState || runtime.status || event.status);
  const reason = metadata.publicReason || metadata.errorMessage || runtime.publicReason || runtime.errorMessage
    || payload.errorMessage || payload.executionResult?.message || payload.message || event.errorCode;
  const stopped = STOPPED.has(state);
  const activity = executionActivity(event,runtime,metadata);
  const result = (index, status = state, terminal = false) => ({ index, status, terminal,
    occurredAt:moment(metadata.occurredAt||event.createTime||event.timestamp),
    ...((event.attemptId || metadata.attemptId) ? { attemptId: event.attemptId || metadata.attemptId } : {}),
    ...(activity ? {activity} : {}),
    ...(metadata.planningOwner ? {planningOwner:metadata.planningOwner} : {}),
    reason: STOPPED.has(status) ? businessReason(reason, status) : '' });
  if (type === 'STAGE_OUTPUT' || type === 'STAGE_REVIEW') {
    const index = REVIEW_STAGES.indexOf(payload.stage);
    if (index < 0) return null;
    const status = type === 'STAGE_OUTPUT' ? (payload.interaction?.state === 'OPEN' ? 'waiting' : 'active')
      : payload.state === 'PENDING' ? 'waiting' : payload.state === 'STOPPED' ? 'cancelled' : 'done';
    return {...result(index, status), stageReview: type === 'STAGE_REVIEW',
      detail: payload.state === 'PENDING' ? '等待确认是否继续' : ''};
  }
  const system=systemProgress(metadata);
  if(system){
    const intermediate = system.status==='done' && (kind==='CLINE_DISCOVERY_SEARCH_TERMS' && metadata.retrievalPurpose==='KNOWLEDGE'
      || kind==='WORKFLOW_NODE' && ['CATALOG_SELECTION','PARAMETER_BINDING'].includes(metadata.nodeType));
    return {...result(system.phase,intermediate?'active':system.status),detail:system.title};
  }
  if(kind==='CODING_TRACE' && Object.hasOwn(PLANNING_NODES,metadata.nodeType)) return null;
  if(kind==='CODING_TRACE'&&workerReceipt(metadata).normalizedType&&activity)
    return result(activity.phase,activity.state);
  if (['RECOVERY_RECONCILED', 'BUDGET_UPDATED'].includes(codingType || type)) {
    return activity ? result(activity.phase, stopped ? state : 'active') : stopped ? result(3) : null;
  }
  if (kind === 'ANALYSIS_OPERATION') return result(3, stopped ? state : 'active');
  if (['ERROR', 'RUNTIME_FAILED', 'RUNTIME_CANCELLED'].includes(type))
    return result(null, type === 'RUNTIME_CANCELLED' ? 'cancelled' : stopped ? state : 'error', true);
  if (['RESULT', 'COMPLETE', 'RUNTIME_COMPLETED', 'FINAL', 'ANSWER'].includes(type)) {
    // An output fragment or a stream-close message is not proof of successful execution.
    const status = businessState(event.status || runtime.status);
    return ['done', 'partial'].includes(status) ? result(4, status, true)
      : STOPPED.has(status) ? result(null, status, true) : null;
  }
  if (type === 'STATUS' || type === 'HEARTBEAT') return stopped ? result(null, state, true) : null;
  if (['NEEDS_CONFIRMATION', 'RUNTIME_CONFIRMATION'].includes(type)) return result(null, 'waiting');
  if (kind === 'CODING_TRACE') {
    const workerType=upper(workerReceipt(metadata).type);
    if(workerType==='PLAN_READY')return result(1,'done');
    if (['MODEL_USAGE','MODEL_TIMING','TOOL_TIMING'].includes(workerType)) return activity ? result(null) : null;
    if (codingType === 'VALIDATION_RECORDED') return result(4, stopped ? state : 'active');
    return result(activity?.phase ?? 3, codingType === 'TASK_FINISHED' ? state : stopped ? state : 'active');
  }
  if (stage === 'RESULT_VALIDATING' || ['RESULT_AGGREGATING', 'RESULT_AGGREGATION_RETRYING', 'FINAL_SYNTHESIS'].includes(stage))
    return result(4, stopped ? state : 'active');
  if (stage === 'CLINE_SUBMITTING' || kind === 'HARNESS_TURN') return result(3, stopped ? state : 'active');
  if (kind === 'ANALYSIS_GRAPH'
      || upper(metadata.type).startsWith('UNIFIED_QUESTION_ANALYSIS_')) return result(3);
  if (stage === 'FILE_REFERENCES_PREPARING' || ['ANALYSIS_TASK_BUILT', 'CODING_REQUEST_VALIDATED', 'CODING_INPUT_PREPARING', 'CODING_INPUT_READY'].includes(kind)
      || stage === 'DATA_PREPARATION_STARTED') return result(2, kind === 'CODING_INPUT_READY' && !stopped ? 'done' : state);
  if (kind === 'SQL_INTENT_IDENTIFIED' || stage === 'PROBLEM_ANALYSIS_PLAN' || stage === 'TASK_CLASSIFICATION'
      || ['KNOWLEDGE_SKILLS', 'MODEL_INFERENCE', 'TOOL_REVIEW_STAGE', 'DAG_VALIDATION', 'DAG_REPAIR'].includes(kind)) return result(1);
  if (upper(metadata.type) === 'LIFECYCLE') {
    const phase = upper(metadata.lifecyclePhase);
    if (phase === 'FINAL_SYNTHESIS') return result(4, stopped ? state : 'active');
    return result(phase === 'STEP_EXECUTION' ? 3 : 1);
  }
  if (['QUESTION', 'TASK_CREATED', 'TASK_STARTED', 'RUNTIME_SUBMITTED', 'RUNTIME_STARTED'].includes(type)) return result(0, stopped ? state : 'done');
  if (type === 'THINK') return null; // A coarse interaction marker does not prove a planning phase.
  if (['PLAN', 'MODEL_REQUEST_STARTED', 'MODEL_RESPONSE_RECEIVED'].includes(type)) return result(1, stopped ? state : type === 'PLAN' ? 'done' : 'active');
  if (['TOOL_CALL', 'TOOL_CALL_STARTED', 'TOOL_STARTED', 'TOOL_RESULT', 'TOOL_COMPLETED', 'TOOL_CALL_COMPLETED', 'TOOL_FAILED'].includes(type))
    return result(2, type === 'TOOL_FAILED' || metadata.success === false || runtime.success === false ? 'error'
      : stopped ? state : ['TOOL_RESULT', 'TOOL_COMPLETED', 'TOOL_CALL_COMPLETED'].includes(type) ? 'done' : 'active');
  if (type === 'RUNTIME_STEP') return result(1, stopped ? state : 'active');
  return stopped ? result(null) : null;
}

export function isBusinessAnalysisEvent(event) {
  return event.toolName === 'coding_agent' || upper(eventMetadata(event).eventKind).startsWith('CODING_');
}

export function taskTimelineRows(events = []) {
  const rows = [];
  const steps = new Set();
  let analysis = null;
  for (const event of events) {
    if (!isBusinessAnalysisEvent(event)) {
      rows.push(event);
      continue;
    }
    if (!analysis) {
      analysis = { eventId: 'business-analysis', type: 'BUSINESS_ANALYSIS', analysisStepCount: 0 };
      rows.push(analysis);
    }
    const stepId = businessEventPresentation(event)?.activity?.id;
    if (stepId) steps.add(stepId);
  }
  if (analysis) analysis.analysisStepCount = steps.size;
  return rows;
}

export function executionDuration(milliseconds) {
  if (milliseconds == null || !Number.isFinite(milliseconds)) return '未记录';
  const seconds = Math.floor(Math.max(0,milliseconds)/1000);
  return `${String(Math.floor(seconds/60)).padStart(2,'0')}:${String(seconds%60).padStart(2,'0')}`;
}
export function executionStatusLabel(status) {
  return {observed:'已记录',active:'进行中',waiting:'等待中',retrying:'重试中',done:'已完成',error:'执行失败',timeout:'已超时',
    cancelled:'已取消',partial:'部分完成',empty:'需要补充输入',pending:'未开始',unrecorded:'未单独记录',
    integrated:'并入分析',stopped:'已终止',unconfirmed:'状态待确认',long_running:'执行时间较长',incomplete:'本步未完成'}[status] || '等待状态';
}

const PHASE_EVENT_TITLES = {
  TASK_STARTED: '已开始处理本轮需求',
  PLAN: '已收到执行计划',
  MODEL_REQUEST_STARTED: '已发起模型请求，等待响应',
  MODEL_RESPONSE_RECEIVED: '已收到模型响应'
};

const OPEN_CODE_ACTIVITY_LABELS = {
  NATIVE_TURN_COMPLETED: 'Agent · 原生回合完成',
  NATIVE_TASK_FAILED: 'OpenCode · 执行失败',
  DELIVERY_SELECTION_INVALID: '交付文件未通过选择校验',
  MODEL_REQUEST_STARTED: '正在请求模型',
  MODEL_REQUEST_COMPLETED: '模型响应已返回',
  TOOL_STARTED: '正在执行工具',
  TOOL_COMPLETED: '工具已返回',
  COMMAND_STARTED: '正在运行命令',
  COMMAND_COMPLETED: '命令已结束',
  ERROR_OCCURRED: '调用异常',
  FILE_CHANGED: '文件已更新',
  NODE_STRUCTURE_CHECK: '正在校验交付内容',
  ARTIFACT_SEALED: '产物已封存',
  ARTIFACT_UPLOADED: '产物已归档'
};

const ANALYSIS_ACTIONS = {
  GROUP:'分组汇总', AGGREGATE:'统计汇总', JOIN:'关联数据表', FILTER:'筛选明细', DETAIL:'读取明细',
  SQL:'执行 SQL 查询', CATALOG:'查看数据目录和字段', HISTORY:'查询历史行情', MARKET:'查询市场数据',
  LOOKUP:'查找证券信息', WEB:'检索公开资料', PYTHON:'运行 Python 计算', REPORT:'生成报告',
  CHART:'生成图表', DIAGNOSE:'核对执行记录'
};
const ANALYSIS_TOOLS = {
  runtime_python_analysis_catalog:'查看数据目录', runtime_python_analysis_profile:'查看数据特征',
  runtime_python_analysis_discover:'查找可用数据', runtime_python_execute:'运行 Python 计算',
  runtime_direct_market_get_history:'查询历史行情', runtime_direct_market_search:'查找证券信息',
  runtime_direct_web_search:'检索公开资料', runtime_analysis_diagnose:'核对执行记录',
  runtime_python_frontend_generate_report:'生成报告', runtime_python_frontend_generate_chart:'生成图表',
  execute:'运行分析代码', todowrite:'更新分析计划', skill:'查阅分析方法',
  runtime_python_analysis_query:'执行 SQL 查询', runtime_python_analysis_explore:'探索数据',
  runtime_python_files:'查看工作区文件', runtime_browser_test:'检查页面显示',
  runtime_python_analysis_run_guide:'运行分析示例', write:'写入文件', edit:'编辑文件',
  runtime_direct_document_search:'检索授权文档', runtime_python_dashboard:'生成交互页面'
};

function analysisToolActivity(receipt, tool, type) {
  const [,action,refs] = /^([A-Z_]+)(?::(s\d{1,4}(?:,s\d{1,4}){0,3}))?$/.exec(receipt.analysisAction || '') || [];
  const subject = Object.hasOwn(ANALYSIS_ACTIONS,action)
    ? ANALYSIS_ACTIONS[action] + (refs ? ' · 表 ' + refs.split(',').join('、') : '')
    : Object.hasOwn(ANALYSIS_TOOLS,tool) ? ANALYSIS_TOOLS[tool] : '';
  const start = type === 'TOOL_STARTED';
  const state = receipt.executionState;
  let status = '已返回';
  if (start) status = '正在';
  else if (state === 'BUDGET_EXHAUSTED') status = '额度已用完';
  else if (state === 'UNKNOWN') status = '结果待确认';
  else if (state === 'NOT_EXECUTED') status = '未执行';
  else if (state === 'SKIPPED') status = '已跳过';
  else if (state === 'FAILED' || type === 'ERROR_OCCURRED') status = '执行失败';
  else if (receipt.sqlComputation === 'reused') status = '已复用结果';
  else if (state === 'SUCCEEDED') status = '已完成';
  const facts = [];
  if (!start && Number.isSafeInteger(receipt.rowCount) && receipt.rowCount >= 0) facts.push('返回 ' + receipt.rowCount + ' 行');
  if (!start && Number.isFinite(receipt.durationMs)) facts.push('用时 ' + executionDuration(receipt.durationMs));
  return {subject,start,status,facts};
}

export function openCodeReceipt(event) {
  const metadata = eventMetadata(event);
  if (metadata.openCode !== true && metadata.openCodeAnalysis !== true) return null;
  const receipt = workerReceipt(metadata);
  const type = ({'turn.completed':'NATIVE_TURN_COMPLETED','task.failed':'NATIVE_TASK_FAILED',
    'delivery.selection.invalid':'DELIVERY_SELECTION_INVALID'})[receipt.nativeEventType] || receipt.normalizedType;
  const eventId = metadata.eventId || event.eventId || metadata.sequence || event.sequence || event.order;
  const stage = metadata.reviewStage === 'UNDERSTAND' ? 'UNDERSTAND' : ({
    INTERPRETATION: 'PLAN', CATALOG_SELECTION: 'PLAN', PARAMETER_BINDING: 'PLAN',
    DATA_EXPLORATION: 'EXPLORE', DATA_ANALYSIS: 'ANALYZE'
  }[metadata.nodeType] || 'EXECUTE');
  const provenance = {attemptId: event.attemptId || metadata.attemptId, stage, taskId: metadata.taskId,
    runId: metadata.runId || event.runId,
    order: Number(event.sequence || event.order || metadata.sequence || 0)};
  const output = metadata.analysisOutput;
  if (typeof output?.text === 'string' && output.text.trim()) {
    return {...provenance, id: `${metadata.taskId}:text:${output.publicTextPart || eventId}`,
      label: '模型输出', analysisOutput: true, text: output.text, pending: output.pending === true};
  }
  if (typeof receipt.publicText === 'string' && ['AGENT_PUBLIC_TEXT', 'AGENT_PUBLIC_TEXT_PREVIEW'].includes(type)) {
    return {...provenance, id: `${metadata.taskId}:text:${receipt.publicTextPart || eventId}`,
      analysisOutput: stage === 'ANALYZE' || metadata.openCodeAnalysis === true,
      label: '模型输出', text: publicAnalysisPreviewText(receipt.publicText), pending: type === 'AGENT_PUBLIC_TEXT_PREVIEW'};
  }
  if (type === 'AGENT_THOUGHT' && typeof receipt.publicActivity === 'string') {
    return {...provenance, id: `${metadata.taskId}:thought:${eventId}`, label: '思考', text: receipt.publicActivity};
  }
  if (receipt.executionStage === 'COMPACTION' && ['MODEL_REQUEST_STARTED', 'MODEL_REQUEST_COMPLETED'].includes(type)) {
    const label = type === 'MODEL_REQUEST_STARTED' ? '正在压缩上下文' :
      receipt.status === 'SUCCEEDED' ? '上下文压缩完成' : '上下文压缩未完成';
    const text = Number.isFinite(receipt.durationMs) ? '用时 ' + executionDuration(receipt.durationMs) : '';
    return {...provenance, id: `${metadata.taskId}:event:${eventId}`, label, text};
  }
  const label = Object.hasOwn(OPEN_CODE_ACTIVITY_LABELS, type) ? OPEN_CODE_ACTIVITY_LABELS[type] : '';
  if (!label) return null;
  const tool = /^[a-z_][a-z0-9_.-]{0,100}$/i.test(receipt.tool || '') ? receipt.tool : '';
  if (stage === 'ANALYZE' && ['shell', 'bash'].includes(tool) && ['TOOL_COMPLETED', 'ERROR_OCCURRED'].includes(type)) {
    const details = type === 'ERROR_OCCURRED' ? [label] : [];
    if (Number.isInteger(receipt.exitCode)) details.push(`退出码 ${receipt.exitCode}`);
    if (Number.isFinite(receipt.durationMs)) details.push(`用时 ${executionDuration(receipt.durationMs)}`);
    if (Number.isInteger(receipt.resultBytes) && receipt.resultBytes > 0) details.push(`输出 ${receipt.resultBytes} B`);
    const output = typeof receipt.publicShellOutput === 'string' ? receipt.publicShellOutput : '';
    return {...provenance, id: `${metadata.taskId}:event:${eventId}`, label: `${tool} · 回执`,
      text: details.join(' · ') || label, output, outputTruncated: receipt.shellOutputTruncated === true};
  }
  if (stage === 'ANALYZE' && tool && ['TOOL_STARTED','TOOL_COMPLETED','ERROR_OCCURRED'].includes(type)) {
    const action = analysisToolActivity(receipt, tool, type);
    if (action.subject || receipt.toolCallId && !action.start) {
      return {...provenance, id: `${metadata.taskId}:event:${eventId}`, label, text: tool, action,
        sql: action.start && typeof receipt.publicSql === 'string' ? receipt.publicSql : '',
        callKey: receipt.toolCallId && JSON.stringify([provenance.attemptId,metadata.taskId,receipt.sessionId,receipt.toolCallId])};
    }
  }
  const details = [tool];
  if (type === 'TOOL_STARTED' && typeof receipt.publicActivity === 'string') details.push(receipt.publicActivity);
  if (Number.isInteger(receipt.rowCount)) details.push(`返回 ${receipt.rowCount} 行`);
  if (Number.isInteger(receipt.exitCode)) details.push(`退出码 ${receipt.exitCode}`);
  if (Number.isFinite(receipt.durationMs)) details.push(`用时 ${executionDuration(receipt.durationMs)}`);
  return {...provenance, id: `${metadata.taskId}:event:${eventId}`, label, text: details.filter(Boolean).join(' · ')};
}

function openCodeRows(steps) {
  const rows = new Map();
  for (const step of [...steps].sort((a, b) => Number(a.sequence || a.order || 0) - Number(b.sequence || b.order || 0))) {
    const row = step.openCodeActivity || openCodeReceipt(step);
    if (!row || row.pending && rows.has(row.id) && !rows.get(row.id).pending) continue;
    rows.set(row.id, row);
  }
  const started = new Map();
  return [...rows.values()].map(row => {
    if (!row.action) return row;
    const {start,subject,status,facts} = row.action;
    if (start && row.callKey) started.set(row.callKey,subject);
    const title = started.get(row.callKey) || subject;
    if (!title) return {...row, text:[row.text,...facts].join(' · ')};
    return {...row, label:start ? '正在' + title : title, text:start ? '' : [status,...facts].join(' · '),
      currentAction:start ? '正在' + title : [title,status,...facts].join(' · ')};
  });
}

export function openCodeActivity(steps = [], {history = false, separatePreview = false} = {}) {
  const rows = openCodeRows(steps);
  if (!history) return rows.filter(row => !row.analysisOutput).slice(-32);
  const preview = separatePreview && rows.findLast(row => row.analysisOutput);
  return rows.filter(row => row !== preview && (row.label || row.text));
}

export function latestOpenCodeAnalysisOutput(steps = []) {
  return publicAnalysisPreviewText(openCodeRows(steps).findLast(row => row.analysisOutput && row.text.trim())?.text);
}

export function publicAnalysisPreviewText(text) {
  return splitThinkBlocks(text).filter(block => block.type === 'text').map(block => block.content).join('').trim();
}

/** Consecutive display aggregation only; retain every original event and operation identity. */
export function userEventTimeline(events = [], { includePhaseEvents = false } = {}) {
  const rows=[],operations=new Map();
  let lastPhase = 0;
  for (const event of [...events].sort((a,b)=>Number(a.sequence||a.order||0)-Number(b.sequence||b.order||0))) {
    let payload=event.payload||{};
    try { if(typeof payload==='string')payload=JSON.parse(payload); } catch { payload={}; }
    const runtime=objectValue(payload.payload||payload),metadata=objectValue(runtime.metadata);
    const worker=workerReceipt(metadata),type=upper(event.type);
    const projection=businessEventPresentation(event),activity=projection?.activity;
    const phase = projection?.index ?? activity?.phase ?? lastPhase;
    lastPhase = phase;
    const phaseTitle = includePhaseEvents && !['STAGE_OUTPUT', 'STAGE_REVIEW'].includes(type)
      ? projection?.detail || PHASE_EVENT_TITLES[type] : '';
    const denied=['AUTHORIZATION_DENIED','PERMISSION_DENIED'].includes(type)
      || ['AUTHORIZATION_DENIED','PERMISSION_DENIED'].includes(upper(metadata.reasonCode||event.errorCode));
    const confirmation=['NEEDS_CONFIRMATION','RUNTIME_CONFIRMATION'].includes(type);
    // Accounting and timing receipts stay in diagnostics, never masquerade as a new business action.
    if(['MODEL_USAGE','MODEL_TIMING','TOOL_TIMING','SESSION_TIMING'].includes(upper(worker.type)) || activity?.state === null) continue;
    if(!activity&&!denied&&!confirmation&&!projection?.terminal&&!phaseTitle) continue;
    const planning=activity?.planning;
    const state=denied?'error':confirmation?'waiting':(includePhaseEvents && planning?.timelineState)
      || (planning && (planning.checkpoint || planning.status==='active')?'observed':activity?.state||projection?.status||'active');
    const critical=denied||confirmation||STOPPED.has(state);
    const attemptId=projection?.attemptId||event.attemptId||metadata.attemptId;
    const key=critical?null:JSON.stringify([attemptId,upper(worker.type)||type,
      metadata.eventKind,worker.tool,activity?.kind,phase,state,planning?.title||phaseTitle,
      includePhaseEvents ? planning?.timelineId : undefined]);
    const labels=OPERATION_LABELS[activity?.kind];
    const sequence=Number(event.sequence||event.order||0);
    const observedAt=activity?.observedAt||projection?.occurredAt||moment(event.createTime||event.timestamp);
    const row={id:`display-${event.eventId||event.id||rows.length}-${sequence}`,count:1,sourceEvents:[event],
      groupKey:key,observedAt,startedAt:activity?.startedAt||observedAt,lastObservedAt:observedAt,
      phase,order:sequence,summary:activity?.summary,
      sequence,state,critical,permissionDenied:denied,
      title:denied?'权限请求被拒绝':confirmation?'需要用户确认':planning?.title || phaseTitle || (labels?(state==='done'?labels[1]:labels[0])
        : projection?.terminal ? ({done:'任务已完成',partial:'已交付部分结果',cancelled:'任务已结束',error:'任务执行失败',timeout:'任务执行超时'})[state] || '任务状态更新' : '任务状态更新'),
      detail:activity?.summary || (planning && !critical ? '' : critical?projection?.reason||businessReason(metadata.publicReason||runtime.errorMessage||payload.errorMessage,state)||
        (confirmation?'请核对请求并确认后继续。':denied?'该操作未获授权，未扩大访问范围。':'执行已停止，请展开技术日志核对。'):
        state==='done'?'已收到操作完成记录。':'等待真实执行回执。'),
      timeLabel:observedAt?new Date(observedAt).toLocaleTimeString('zh-CN',{hour12:false}):'时间未记录',
      statusLabel:executionStatusLabel(state),durationLabel:executionDuration(activity?.durationMs)};
    const lifecycleIdentity=activity&&(['KNOWLEDGE','NEWS','MARKET'].includes(activity.kind)
      ?worker.toolCallId||worker.operationId||metadata.operationId||activity.id:activity.id);
    const lifecycleKey = planning
      ? includePhaseEvents && planning.timelineId && JSON.stringify([attemptId, phase, planning.timelineId])
      : activity && [attemptId||'',metadata.taskId||event.runId||'',activity.kind,lifecycleIdentity].join(':');
    const previous=lifecycleKey&&operations.get(lifecycleKey);
    if(previous && ['active','waiting'].includes(previous.state)) {
      // Replace the start state for THIS operation, retaining both raw receipts.
      // An old start row must not keep spinning after its completion is observed.
      const originalId=previous.id,sourceEvents=[...previous.sourceEvents,event];
      const ongoing=['active','waiting'].includes(state);
      const duration=activity.durationMs??(!ongoing&&activity.observedAt&&previous.observedAt?activity.observedAt-previous.observedAt:null);
      Object.assign(previous,row,{id:originalId,order:previous.order,sourceEvents,
        startedAt:previous.startedAt||row.startedAt,lastObservedAt:Math.max(previous.lastObservedAt,row.lastObservedAt),
        observedAt:ongoing?previous.observedAt:row.observedAt,
        durationLabel:executionDuration(duration)});
    } else if(previous && ['done','partial',...STOPPED].includes(previous.state) && ['active','waiting'].includes(state)) {
      // A late heartbeat for a settled identity is evidence, not a new execution.
      previous.sourceEvents.push(event);previous.sequence=row.sequence;
    } else {
      rows.push(row);if(lifecycleKey)operations.set(lifecycleKey,row);
    }
  }
  const grouped=[];
  for(const row of rows) {
    const last=grouped.at(-1);
    if(row.groupKey && row.groupKey===last?.groupKey) {
      last.count++;last.sourceEvents.push(...row.sourceEvents);last.sequence=row.sequence;
      last.lastObservedAt=Math.max(last.lastObservedAt,row.lastObservedAt);
    }else grouped.push({...row,sourceEvents:[...row.sourceEvents]});
  }
  return grouped;
}

export function userFacingTimelineActivity(row, terminal) {
  if (terminal && ['active', 'waiting', 'retrying'].includes(row.state)) {
    return {...row, state:'unrecorded', statusLabel:executionStatusLabel('unrecorded'), detail:'本次任务已结束，该操作未收到独立结束事件。'};
  }
  if (!terminal && STOPPED.has(row.state) && !row.sourceEvents.some(event => businessEventPresentation(event)?.terminal)) {
    return {...row, state:'incomplete', statusLabel:executionStatusLabel('incomplete'),
      critical:row.permissionDenied, title:row.permissionDenied ? row.title : '已收到步骤回执',
      detail:row.permissionDenied ? '该步骤未获授权。' : ''};
  }
  return row;
}

/** Read model only: phases and operations derive from persisted receipts; clocks never advance progress. */
export function executionWorkbench(events = [], task = {}, now = Date.now(), policy = {}) {
  const localNow=now;
  const serverClock=moment(task.runtimeHeartbeat?.timestamp),localReceipt=Number(task.runtimeHeartbeat?.receivedAt||0);
  if(serverClock&&localReceipt)now=serverClock+(localNow-localReceipt);
  const phaseTask={...task,attemptId:task.executionSnapshot?.attemptId||task.attemptId,
    canonicalState:task.executionSnapshot?.canonicalState||task.canonicalState};
  let progress = businessTaskProgress(events,phaseTask);
  const ordered = [...events].sort((a,b)=>Number(a.sequence||a.order||0)-Number(b.sequence||b.order||0))
    .map(businessEventPresentation).filter(Boolean);
  const attempt = task.executionSnapshot?.attemptId || task.attemptId || ordered.findLast(value=>value.attemptId)?.attemptId;
  const scoped = attempt && ordered.some(value=>value.attemptId) ? ordered.filter(value=>value.attemptId===attempt) : ordered;
  const operations = new Map();
  for (const observation of scoped) {
    const next = observation.activity;if (!next) continue;
    const previous = operations.get(next.id);
    if (previous && next.sequence && previous.sequence && next.sequence <= previous.sequence) continue;
    const explicitRetry = previous && next.retryAttempt > previous.retryAttempt;
    const state = previous && !explicitRetry && (STOPPED.has(previous.state)
      || !['KNOWLEDGE','NEWS','MARKET'].includes(next.kind) && previous.state === 'done' && ['active','waiting',null].includes(next.state))
      ? previous.state : next.state || previous?.state || 'waiting';
    const changed = !previous || state!==previous.state || !!next.planning?.checkpoint;
    operations.set(next.id,{...previous,...next,state,
      startedAt: (explicitRetry ? 0 : previous?.startedAt) || next.startedAt || (['active','waiting','retrying'].includes(state)?next.observedAt:0),
      finishedAt: ['KNOWLEDGE','NEWS','MARKET'].includes(next.kind) && state === 'active' ? 0 : next.finishedAt || (explicitRetry ? 0 : previous?.finishedAt) || (['done','partial',...STOPPED].includes(state)?next.observedAt:0),
      durationMs: next.durationMs ?? (explicitRetry ? null : previous?.durationMs) ?? null,
      changedAt: changed ? next.observedAt : previous.changedAt,
      lastSeenAt: Math.max(previous?.lastSeenAt||0,next.observedAt||0),
      retryAttempt:Math.max(previous?.retryAttempt||0,next.retryAttempt||0)});
  }
  const values=[...operations.values()];
  const nativeDispatch=events.some(event=>eventMetadata(event).eventKind==='CODING_TASK_SUBMITTED');
  const nativeReceipts=events.some(event=>Boolean(workerReceipt(eventMetadata(event)).normalizedType)
    && !Object.hasOwn(PLANNING_NODES,eventMetadata(event).nodeType));
  const nativeHistoryMissing=nativeDispatch&&!nativeReceipts;
  // A local operation failure may recover; only an explicit repair receipt for
  // that same operation can clear it. Parent terminal failures remain authoritative.
  const recovered = observation => {
    const latest=operations.get(observation?.activity?.id);
    return STOPPED.has(observation?.status) && latest && !STOPPED.has(latest.state)
      && latest.retryAttempt > observation.activity.retryAttempt;
  };
  if (scoped.some(recovered)) {
    progress=businessTaskProgress(events.filter(event=>!recovered(businessEventPresentation(event))),phaseTask);
  }
  const phases=progress.steps.map(step=>({...step}));
  for(const [index,step]of phases.entries()) {
    if (!progress.terminal && STOPPED.has(step.status)) {
      step.status='incomplete';step.detail='';
    }
    if(step.status==='done'&&!scoped.some(value=>value.index===index&&value.status==='done')) {
      step.status='unrecorded';step.detail='本阶段未收到独立完成事件，不计为已完成。';
    }
  }
  const active=values.filter(operation=>['active','waiting','retrying'].includes(operation.state));
  for (const operation of active) {
    if (!progress.terminal) {
      phases[operation.phase].status=operation.retryAttempt>0?'retrying':operation.state;
    }
  }
  const snapshot=task.executionSnapshot||task;
  const startedAt=moment(snapshot.createTime)||scoped.find(value=>value.occurredAt>0)?.occurredAt||Number(task.startedAt)||0;
  const finishedAt=moment(snapshot.finishedAt)||scoped.findLast(value=>value.terminal&&value.occurredAt>0)?.occurredAt||moment(task.finishedAt);
  const elapsedMs=startedAt && (!progress.terminal || finishedAt || Number.isFinite(task.latencyMs))
    ? Math.max(0,(progress.terminal ? finishedAt || startedAt+task.latencyMs : now)-startedAt) : null;
  const heartbeat=task.runtimeHeartbeat||{};
  const interval=Number(heartbeat.heartbeatIntervalMs);
  const receivedAt=Math.max(Number(heartbeat.receivedAt||0),Number(task.statusReceivedAt||0));
  const transportStale=!progress.terminal&&interval>0&&receivedAt>0&&localNow-receivedAt>interval*3;
  const currentOperation=progress.terminal ? null : active.sort((a,b)=>b.sequence-a.sequence)[0];
  const warningMs=Number(policy.longOperationWarningMs||60000);
  const longOperation=currentOperation?.startedAt>0&&now-currentOperation.startedAt>warningMs;
  const executionUnconfirmed=currentOperation?.timeBasis==='OBSERVED_STATE'&&currentOperation.lastSeenAt>0&&now-currentOperation.lastSeenAt>warningMs;
  const modelRounds=values.filter(operation=>operation.kind==='MODEL'&&operation.state==='done').length;
  const noExecutionResult=!values.some(operation=>operation.kind==='EXECUTION'&&operation.state==='done');
  const repeatedResponses=!progress.terminal&&modelRounds>=Number(policy.responseRoundWarningCount||5)&&noExecutionResult;
  let status=progress.terminal ? progress.status : 'active';
  if (!progress.terminal) status=transportStale||executionUnconfirmed?'unconfirmed'
    :currentOperation?.retryAttempt>0 || progress.status==='retrying'?'retrying'
      :longOperation||repeatedResponses?'long_running':currentOperation?.state||progress.status;
  const alerts=[];
  if(nativeHistoryMissing)alerts.push('原生执行回执尚未同步，操作数量未提供；可在 任务监控查看已保存的原始记录。');
  if(task.progressHydrating)alerts.push('正在同步完整运行记录，当前显示上次收到的执行依据。');
  if(task.historyIncomplete)alerts.push('历史执行记录尚未完整同步，统计仅覆盖当前已收到的操作。');
  if(transportStale)alerts.push('状态同步已中断；当前执行状态无法确认。以下保留最后收到的执行记录。');
  if(executionUnconfirmed&&!transportStale)alerts.push('超过页面运行状态确认提醒间隔，尚未收到新的执行节点确认，无法确认该操作当前仍在执行。');
  if(longOperation&&!transportStale)alerts.push(`当前操作已持续 ${executionDuration(now-currentOperation.startedAt)}，正在等待完成回执。`);
  if(repeatedResponses)alerts.push(`已收到 ${modelRounds} 轮分析响应，尚未收到计算完成结果。`);
  const latest=[...values].sort((a,b)=>(b.changedAt-a.changedAt)||(b.sequence-a.sequence));
  const latestAt=latest[0]?.changedAt||0;
  const lastPlanUpdate=progress.current===2 && latest[0]?.planning ? latest[0].planning.title : '';
  const rows=latest.map(operation=>{
    const label=OPERATION_LABELS[operation.kind];
    const state=progress.terminal&&['active','waiting'].includes(operation.state)?'unrecorded':operation.state;
    const title=operation.planning?.title || (state==='done'?label[1]:STOPPED.has(state)?`${label[0].replace(/正在|正在执行/g,'')}未完成`
      :operation.kind==='EXECUTION'&&state==='waiting'?'计算请求已提交，等待执行确认':label[0]);
    const duration=operation.durationMs??(operation.startedAt ? Math.max(0,(operation.finishedAt||(!progress.terminal?now:operation.lastSeenAt))-operation.startedAt) : null);
    return {...operation,state,title,statusLabel:executionStatusLabel(state),durationLabel:executionDuration(duration),
      timeLabel:operation.changedAt?new Date(operation.changedAt).toLocaleTimeString('zh-CN',{hour12:false}):'时间未记录',
      detail:operation.reason||(state==='unrecorded'?'任务已结束，本操作的独立结束事件未记录。'
        :operation.retryAttempt>0?`正在进行第 ${operation.retryAttempt} 次修复尝试。`
          :state==='done'?'已收到该操作的真实完成记录。'
            :operation.timeBasis==='OBSERVED_STATE'?'已收到执行节点状态；时长从首次确认开始计算。':'等待该操作的后续执行事件。')};
  });
  // Union intervals by category: parallel operations are never double counted in a category.
  const timings=Object.keys(OPERATION_LABELS).map(kind=>{
    const intervals=values.filter(operation=>operation.kind===kind&&operation.startedAt>0)
      .map(operation=>[operation.startedAt,operation.finishedAt||(!progress.terminal?now:operation.lastSeenAt)])
      .sort((a,b)=>a[0]-b[0]);
    let sum=0,end=0;
    for(const [start,finish]of intervals){if(finish>Math.max(start,end))sum+=finish-Math.max(start,end);end=Math.max(end,finish);}
    return {kind,label:{MODEL:'分析响应',PLAN:'需求识别',DATA:'数据操作',PROGRAM:'分析准备',CODE_CHECK:'设置检查',EXECUTION:'计算执行',VALIDATION:'结果校验',TOOL:'原生工具'}[kind],
      durationLabel:intervals.length?executionDuration(sum):'未单独记录'};
  });
  const phase=progress.current;
  let phaseStartedAt=0,lastPhase=null;
  for(const observation of scoped) if(observation.index!=null && observation.index!==lastPhase) {
    lastPhase=observation.index;phaseStartedAt=observation.occurredAt||observation.activity?.observedAt||0;
  }
  return {...progress,steps:phases,status,statusLabel:executionStatusLabel(status),
    visibleActivities:userEventTimeline(events).map(row=>userFacingTimelineActivity(row, progress.terminal)),
    phaseElapsedLabel:phaseStartedAt?executionDuration((progress.terminal?finishedAt||phaseStartedAt:now)-phaseStartedAt):'未单独记录',
    completed:phases.filter(step=>step.status==='done').length,
    phaseTitle:phases[phase-1].title,completedLabel:`${String(phases.filter(step=>step.status==='done').length).padStart(2,'0')} / ${String(progress.total).padStart(2,'0')}`,
    completedOperations:nativeHistoryMissing?null:values.filter(operation=>operation.state==='done').length,
    elapsedLabel:executionDuration(elapsedMs),activities:rows.slice(0,6),allActivities:rows,timings,alerts,
    currentActivity:rows.find(operation=>operation.id===currentOperation?.id)?.title|| (progress.terminal?'本次任务已结束':lastPlanUpdate || '等待新的执行状态'),
    currentEvidenceLabel:currentOperation?.timeBasis==='OBSERVED_STATE'?`最近执行确认：${executionDuration(now-currentOperation.lastSeenAt)} 前`
      :currentOperation?'依据最近收到的操作事件':'尚无独立操作确认',
    latestActivityLabel:latestAt?`${executionDuration(now-latestAt)} 前`:'尚无操作记录',
    transportLabel:progress.terminal?'已收到任务终态':transportStale?'状态同步中断':receivedAt?'状态同步正常':'等待状态同步',
    lastHeartbeatLabel:receivedAt?executionDuration(localNow-receivedAt)+' 前':'尚未收到',attemptId:attempt||'',
    warningThresholdLabel:executionDuration(warningMs)};
}

/** Five stable slots, aggregated from typed observations rather than event counts/time. */
export function businessTaskProgress(events = [], task = {}) {
  const parentState = upper(task.canonicalState || task.status);
  const activeParent = ['SUBMITTED','AUTHORIZING','PLANNING','PLAN_VALIDATING','EXECUTING','EVALUATING',
    'REPAIRING','DELIVERING','PENDING','CLAIMED','RUNNING','RETRY_WAIT','WAIT_MODEL','WAIT_TOOL',
    'WAITING_APPROVAL','WAIT_CONFIRMATION','WAITING_CONFIRM','WAITING','STREAMING','FINALIZING'].includes(parentState);
  const steps = BUSINESS_STEPS.map((title, index) => ({ id: `business-step-${index + 1}`, title,
    number: index + 1, total: BUSINESS_STEPS.length, status: 'pending', detail: '', children: [] }));
  let current = 0;
  let terminal = false;
  let approvedStage = -1;
  const apply = (value) => {
    if (!value) return;
    const failedIndex = steps.findIndex(step => STOPPED.has(step.status));
    if (!activeParent && failedIndex >= 0 && !STOPPED.has(value.status)) return;
    const index = value.index ?? (failedIndex >= 0 ? failedIndex : current);
    const step = steps[index];
    if ((activeParent || !STOPPED.has(step.status)) && !(terminal && !value.terminal)) {
      step.status = value.status;
      step.detail = value.reason || value.detail || '';
    }
    if (!(terminal && !value.terminal)) current = index;
    terminal ||= !activeParent && value.terminal;
  };
  // Work on a copy: the original event sequence remains available for diagnostics.
  const observations = [...events].sort((a, b) => Number(a.sequence || a.order || 0) - Number(b.sequence || b.order || 0))
    .map(businessEventPresentation).filter(Boolean);
  const attempt = task.attemptId || task.executionAttemptId || observations.findLast(value => value.attemptId)?.attemptId;
  const scoped = attempt && observations.some(value => value.attemptId)
    ? observations.filter(value => value.attemptId === attempt) : observations;
  scoped.forEach(value => {
    if (value.stageReview && value.status === 'done') approvedStage = Math.max(approvedStage, value.index);
    if (!value.stageReview && !value.terminal && value.index != null && value.index <= approvedStage) return;
    apply(value);
  });
  if (scoped.some(value => value.planningOwner === 'ANALYSIS_WORKER') && steps[1].status === 'pending') {
    steps[1].status = 'integrated';steps[1].detail = '需求理解与分析执行合并进行，未单独计为完成阶段。';
  }
  steps.forEach((step,index) => {
    if (index < current && step.status === 'pending') {step.status='unrecorded';step.detail='已进入后续阶段，本阶段未单独记录，不计为已完成。';}
  });
  if (parentState) {
    const status = businessState(parentState);
    if (STOPPED.has(status)) apply({ status, terminal: true, reason: businessReason(task.errorMessage, status) });
    else if (['done', 'partial'].includes(status) && task.canonicalState) {
      // The parent is authoritative about task completion; earlier failed
      // operations stay visible as historical facts even after a successful repair.
      steps[4].status=status;current=4;terminal=true;
    }
    else if (['done', 'partial'].includes(status)) apply({ index: 4, status, terminal: true });
    else if (parentState === 'WAITING' || parentState === 'WAIT_CONFIRMATION') apply({ status: 'waiting' });
  }
  if (steps.every(step => step.status === 'pending') && !terminal && parentState) steps[0].status = 'active';
  const blocked = steps.find(step => STOPPED.has(step.status));
  if (terminal) steps.forEach(step => {
    if (step.status === 'active') step.status = blocked ? 'stopped' : steps[4].status === 'done' ? 'done' : 'partial';
    if (step.status === 'pending' && !blocked) step.status = 'unrecorded';
  });
  const parentCompleted=Boolean(task.canonicalState) && ['done','partial'].includes(businessState(parentState)) && terminal;
  const status = activeParent ? (['RETRY_WAIT','REPAIRING'].includes(parentState) ? 'retrying'
    : ['WAITING_APPROVAL','WAIT_CONFIRMATION','WAITING_CONFIRM','WAITING'].includes(parentState) ? 'waiting' : 'active')
    : parentCompleted ? businessState(parentState) : blocked?.status || (terminal ? steps[4].status : steps.some(step => step.status === 'waiting') ? 'waiting' : 'active');
  const number = parentCompleted ? 5 : activeParent ? current+1 : blocked?.number || current + 1;
  return { steps, current: number, total: steps.length, label: `${number}/${steps.length}`, status,
    completed: steps.filter(step => step.status === 'done').length, terminal,
    reason: terminal && !parentCompleted ? blocked?.detail || '' : '' };
}

/**
 * Maps structured Runtime observation metadata to timeline semantics. The UI
 * must never infer failures or repairs by matching human-readable log text.
 */
export function runtimeObservationPresentation(runtimePayload = {}) {
  const metadata = objectValue(runtimePayload.metadata);
  const eventKind = upper(metadata.eventKind);
  const eventState = upper(metadata.eventState);
  const type = upper(metadata.type);
  const stage = upper(metadata.stage);
  const system = systemProgress(metadata);
  if (system) return { title:system.title, toolName:'runtime', status:system.status==='retrying'?'active':system.status };
  if (eventKind === 'FILE_ANALYSIS') {
    const titles = { FILE_REFERENCES_PREPARING: '正在准备分析数据', CLINE_SUBMITTING: '正在分析',
      RESULT_VALIDATING: '正在生成结果' };
    return { title: titles[stage] || '文件分析任务', toolName: 'runtime',
      status: eventState === 'FAILED' ? 'error' : eventState === 'CANCELLED' ? 'cancelled'
        : eventState === 'COMPLETED' ? 'done' : 'active' };
  }
  if (eventKind === 'CODING_TRACE') {
    const titles = { TASK_CREATED: '创建 Python 分析任务', TASK_STARTED: '开始自主编程',
      CODE_COMMITTED: 'Python 代码已归档', EXECUTION_STARTED: '执行 Python 程序',
      EXECUTION_FINISHED: 'Python 执行已返回', VALIDATION_RECORDED: '校验计算结果',
      BUDGET_UPDATED: '更新执行预算', CANCELLATION_REQUESTED: '正在取消执行',
      RECOVERY_RECONCILED: '编程交互进展', TASK_FINISHED: 'Python 分析结束' };
    return { title: titles[metadata.codingEventType] || 'Python 分析进展', toolName: 'coding_agent',
      status: eventState === 'FAILED' ? 'error' : eventState === 'CANCELLED' ? 'cancelled'
        : ['CREATED', 'RUNNING'].includes(eventState) ? 'active' : 'done' };
  }
  if (eventKind === "HARNESS_TURN") {
    const titles = { MODEL_RETURNED: "模型已返回探索请求", EVIDENCE_REQUEST_STARTED: "正在执行取证操作",
      EVIDENCE_REQUEST_FINISHED: `取证已返回 ${metadata.completedRequestCount ?? 0}/${metadata.requestCount ?? 0}` };
    return { title: titles[stage] || "模型分析与证据访问", toolName: "model_native_harness",
      status: eventState === "FAILED" ? "error" : ["STARTED", "RUNNING"].includes(eventState) ? "active" : "done" };
  }
  if (eventKind === 'VISUALIZATION_PLANNING') {
    return { title: '图形化规划', toolName: 'visualization_planning', status: 'done' };
  }
  if (eventKind === "ANALYSIS_GRAPH" || type.startsWith("UNIFIED_QUESTION_ANALYSIS_")) {
    const state = eventState || (type.endsWith("_STARTED") ? "STARTED"
      : type.endsWith("_FAILED") ? "FAILED" : "COMPLETED");
    return {
      title: state === "STARTED" ? "分析全部数据" : state === "COMPLETED"
        ? "全部数据分析完成" : state === "CANCELLED" ? "数据分析已停止" : ["PARTIAL", "PARTIAL_SUCCESS"].includes(state) ? "数据分析部分成功" : "数据分析未完成",
      toolName: "analysis_graph",
      status: state === "STARTED" ? "active" : state === "COMPLETED"
        ? "done" : state === "CANCELLED" ? "cancelled" : ["PARTIAL", "PARTIAL_SUCCESS"].includes(state) ? "partial" : "error"
    };
  }
  if (eventKind === "KNOWLEDGE_SKILLS") {
    if (stage === "SKILLS_EXTRACTED") {
      return {
        title: "\u63d0\u53d6 Knowledge Skills",
        toolName: "knowledge_skills",
        status: eventState === "FAILED" ? "error" : "done"
      };
    }
    const applied = eventState === "APPLIED" || metadata.applied === true;
    return {
      title: applied ? "\u5e94\u7528 Knowledge Skills" : "Knowledge Skills \u672a\u5e94\u7528",
      toolName: "knowledge_skills",
      status: applied ? "done" : "warning"
    };
  }
  if (eventKind === "TOOL_REVIEW_STAGE") {
    const titles = { TOOL_RESULT_REVIEW_COVERAGE: "模板覆盖检查", TOOL_RESULT_REVIEW_BINDING: "受控参数绑定" };
    return { title: titles[upper(metadata.modelPhase)] || "工具结果审查阶段", toolName: "tool_review_stage",
      status: eventState === "FAILED" ? "error" : (eventState === "COMPLETED" ? "done" : "active") };
  }
  if (eventKind === "MODEL_INFERENCE") {
    const phase = upper(metadata.modelPhase);
    const title = phase === "TOOL_RESULT_REVIEW" ? "模型审查工具结果" : "模型分析中";
    return {
      title,
      toolName: "model_inference",
      status: eventState === "FAILED" ? "error" : (eventState === "COMPLETED" ? "done" : "active")
    };
  }
  if (type.startsWith("BUSINESS_ANALYSIS_") || type === "BUSINESS_ANALYSIS_PROGRESS") {
    if (stage === "DATA_PREPARATION_STARTED") {
      return { title: "准备业务数据", toolName: "业务分析", status: "active" };
    }
    if (["RESULT_AGGREGATING", "RESULT_AGGREGATION_RETRYING"].includes(stage)) {
      return { title: "汇总分析结果", toolName: "业务分析", status: "active" };
    }
    if (["DATA_PROCESSING_COMPLETED", "BUSINESS_RESULT_READY"].includes(stage)) {
      return { title: "业务分析完成", toolName: "业务分析", status: "done" };
    }
    if (["PARTIAL_DATA_UNAVAILABLE", "DATA_PROCESSING_FAILED"].includes(stage)) {
      return { title: "部分业务数据未完成", toolName: "业务分析", status: "warning" };
    }
    if (stage === "DATA_PROCESSING_CANCELLED") {
      return { title: "业务分析已取消", toolName: "业务分析", status: "cancelled" };
    }
    return { title: "处理业务数据", toolName: "业务分析", status: "active" };
  }
  if (eventKind === "DAG_REPAIR") {
    if (eventState === "STARTED") {
      return { title: "DAG 自动修复", toolName: "dag_repair", status: "repairing" };
    }
    if (eventState === "APPLIED") {
      return { title: "DAG 自动修复", toolName: "dag_repair", status: "repaired" };
    }
    return { title: "DAG 修复未通过", toolName: "dag_repair", status: "warning" };
  }
  if (eventKind === "DAG_VALIDATION" && metadata.plannerEnhancementStatus === "WORKFLOW_ASSEMBLY_REJECTED") {
    return { title: "工作流组装失败", toolName: "dag_validation", status: "warning" };
  }
  if (metadata.plannerGenerationMode === "CLINE_NATIVE") {
    const result = metadata.plannerEnhancementStatus;
    if (!result) return { title: "Cline ????????", toolName: "plan_enhancement", status: "active" };
    return result === "PLAN_ACCEPTED"
      ? { title: "Cline ?????????", toolName: "plan_enhancement", status: "done" }
      : { title: "Cline ?????????", toolName: "plan_enhancement", status: "warning" };
  }
  if (metadata.plannerGenerationMode === "CLINE_SKILL_FALLBACK") {
    const result = metadata.plannerEnhancementStatus;
    if (!result) return { title: "Cline ????", toolName: "plan_enhancement", status: "active" };
    return result === "PLAN_ACCEPTED"
      ? { title: "Cline ??????", toolName: "plan_enhancement", status: "done" }
      : { title: "Cline ???????", toolName: "plan_enhancement", status: "warning" };
  }
  if (eventKind === "DAG_VALIDATION") {
    return eventState === "FAILED"
      ? { title: "检测到 DAG 漂移", toolName: "dag_validation", status: "warning" }
      : { title: "DAG 审核通过", toolName: "dag_validation", status: "done" };
  }
  // Compatibility for lifecycle events persisted by older Runtime builds. They
  // already carry typed validation flags, but did not yet publish eventKind.
  // Do not inspect contentPreview here: status must stay protocol-driven.
  if (type === "LIFECYCLE" && ("valid" in metadata || "executable" in metadata)) {
    const failed = metadata.valid === false || metadata.executable === false;
    return failed
      ? { title: "执行计划校验失败", toolName: "dag_validation", status: "warning" }
      : { title: "执行计划校验通过", toolName: "dag_validation", status: "done" };
  }
  if (type === "LIFECYCLE") {
    const lifecyclePhase = upper(metadata.lifecyclePhase);
    const phases = {
      PROBLEM_IDENTIFICATION: { title: "理解问题", status: "done" },
      TOOL_DISCOVERY: { title: "发现可用能力", status: "done" },
      PLAN_GENERATION: { title: "生成执行计划", status: "done" },
      PLAN_EVALUATION: { title: "校验执行计划", status: "done" },
      STEP_EXECUTION: { title: "执行计划", status: "active" },
      FINAL_SYNTHESIS: { title: "生成回答", status: "active" },
      DRIVER_CHALLENGE_REPAIR: { title: "补充分析", status: "active" }
    };
    return {
      ...(phases[lifecyclePhase] || { title: "后端处理中", status: "active" }),
      toolName: "agent_lifecycle"
    };
  }
  if (metadata.success === false || type === "TOOL_FAILURE") {
    return { title: "工具执行失败", status: "error" };
  }
  return null;
}

export function runtimeObservationIdentity(runtimePayload = {}) {
  const metadata = objectValue(runtimePayload.metadata);
  if (upper(metadata.eventKind)==='WORKFLOW_NODE' && Object.hasOwn(WORKFLOW_NODES,metadata.nodeType)) {
    return `workflow-node:${metadata.nodeType}`;
  }
  if (upper(metadata.eventKind)==='CLINE_DISCOVERY_SEARCH_TERMS' && metadata.retrievalPurpose==='KNOWLEDGE') {
    return `knowledge-search-terms:${metadata.stepId ?? 'run'}`;
  }
  if (upper(metadata.eventKind) === 'CODING_TRACE') {
    return `coding:${metadata.taskId}:${metadata.eventId || metadata.sequence}`;
  }
  if (upper(metadata.eventKind) === "HARNESS_TURN") {
    return `harness-turn:${metadata.datasetFingerprint || "run"}:${metadata.turn || "unknown"}`;
  }
  if (upper(metadata.eventKind) === "ANALYSIS_GRAPH"
      || upper(metadata.type).startsWith("UNIFIED_QUESTION_ANALYSIS_")) {
    return `analysis-graph:${metadata.graphId || "unified-question-analysis"}`;
  }
  if (upper(metadata.eventKind) === "KNOWLEDGE_SKILLS") {
    return `knowledge-skills:${metadata.stage || "unknown"}`;
  }
  if (upper(metadata.eventKind) === "MODEL_INFERENCE") {
    return `model-inference:${metadata.modelPhase || "unknown"}:${metadata.stepId || "run"}`;
  }
  if (upper(metadata.eventKind) === "TOOL_REVIEW_STAGE") {
    return `tool-review-stage:${metadata.modelPhase || "unknown"}:${metadata.stepId || "run"}:${metadata.attempt || 1}`;
  }
  if (upper(metadata.type) === "BUSINESS_ANALYSIS_PROGRESS" && metadata.progressId) {
    return `business-analysis:${metadata.progressId}`;
  }
  if (upper(metadata.eventKind) === "DAG_VALIDATION"
      || (upper(metadata.type) === "LIFECYCLE" && ("valid" in metadata || "executable" in metadata))) {
    return `dag-validation:${metadata.stage || "unknown"}`;
  }
  if (upper(metadata.type) === "LIFECYCLE" && metadata.lifecyclePhase) {
    return `lifecycle:${metadata.lifecyclePhase}:${metadata.stage || "run"}`;
  }
  if (upper(metadata.eventKind) !== "DAG_REPAIR") return "";
  const repairEvent = objectValue(metadata.repairEvent);
  const attempt = metadata.repairAttempt ?? repairEvent.repairAttempt;
  return attempt === undefined || attempt === null || String(attempt).trim() === ""
    ? ""
    : `dag-repair:${attempt}`;
}
