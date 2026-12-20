import {modelInfoPath, skillPath} from './opencode-discovery.mjs';
import {createHmac,timingSafeEqual,createHash} from 'node:crypto';
import {interpretationPlanArtifact,validDeliveryRules} from './delivery-manifest.mjs';
import {nativeEditorSchema,NATIVE_EDITOR_TEXT_LIMIT} from './native-editor-schema.mjs';
import {nodeArtifactPaths} from './node-validation.mjs';
const identifier=/^[a-zA-Z0-9][a-zA-Z0-9_-]{0,95}$/;
export const USER_MANAGED_DEADLINE=Date.parse('9999-12-31T23:59:59.999Z');
export const hasTaskDeadline=contract=>contract.userManagedDeadline!==true;
export const contractHash=c=>createHash('sha256').update(JSON.stringify(c)).digest('hex');
export function signContract(contract,key){const body=Buffer.from(JSON.stringify(contract)).toString('base64url');return body+'.'+createHmac('sha256',key).update(body).digest('base64url');}
export const runtimeModelProfile=m=>'runtime-'+createHash('sha256').update(m.logicalName+'\0'+m.providerModel).digest('hex');
export const calendarPath = '/system-calendar/mcp';
export const calendarTools = Object.freeze(['get_calendar_context','is_trading_day','get_previous_trading_day',
 'get_next_trading_day','get_trading_days','offset_trading_day','is_workday','offset_workday','get_workdays']);
export const templateWorkflowTools = Object.freeze(['search_assets','list_templates','describe_template','execute_template','get_execution_status','get_dataset']);
export const workflowPath = '/template-workflow/mcp';
export const openCodeResourceTools = [...templateWorkflowTools,'python_programs', 'business_agents', 'web_search', 'web_fetch', 'document_search', 'market_search',
 'market_resolve_security', 'market_get_history', 'market_get_indicators', 'market_get_snapshot'];
export const openCodeStudioTools = ['workspace_metadata','workspace_validate'];
export const allowsOpenCodeRuntimeTool = (contract,tool) => contract.openCodeStudio === 'SQL'
 ? openCodeStudioTools.includes(tool) : !contract.openCodeStudio && openCodeResourceTools.includes(tool);
export function permitsNativeBrokerRequest(contract, method, path) {
 if(contract.engineType==='OPENCODE'){
  if(method==='GET')return path===modelInfoPath;
  if(path===skillPath)return method==='POST'&&contract.toolPermissions?.includes('skills')===true;
 }
 return contract.engineType!=='OPENCODE'||method==='POST'
  &&(['/model/v1/chat/completions','/model/v1/responses'].includes(path)
    || path === calendarPath
    || path === workflowPath && !contract.openCodeStudio && templateWorkflowTools.every(t => contract.runtimeTools?.includes(t))
    || path === '/mcp' && Array.isArray(contract.runtimeTools) && contract.runtimeTools.some(tool => allowsOpenCodeRuntimeTool(contract,tool)));
}
export function studioMcpPermission(contract,tenant,tool){
 if(!contract.studioBudget||tenant.mcp?.authMode!=='native-runtime')return false;
 const name=tool.replace(/^(runtime|tenant_data)__/, '');
 return ['workspace_metadata','workspace_validate'].includes(name)&&contract.runtimeTools?.includes(name);
}
export function publishedTemplatePermission(contract,tenant,tool){
 return tenant.mcp?.authMode==='native-runtime'
  && ['execute_published_template','tenant_data__execute_published_template','runtime__execute_published_template'].includes(tool)
  && contract.runtimeTools?.includes('execute_published_template');
}
export const isNativeAnalysis=c=>c.nativeTaskKind===undefined?!!c.analysisMetadataPath:c.nativeTaskKind==='DATA_ANALYSIS';
export const isNativeCoding=c=>c.version===2&&c.nativeTaskKind==='GENERIC'&&!c.nodeArtifactContract&&!c.composableReport;
export const isLocalAnalysisContinuationSource=c=>c.version===2&&c.nativeTaskKind==='DATA_ANALYSIS'
 &&!!c.analysisMetadataPath&&!c.nodeArtifactContract&&!c.publishedAnalysisProgram&&!c.composableReport
 &&!c.runtimeTools?.length&&!c.dataPermissions?.length
 &&c.toolPermissions?.every(tool=>['read_files','search_codebase','editor','apply_patch','skills','run_commands'].includes(tool));
export function nativeWorkerAnalysisProfile(contract){
 return contract.analysisMetadataPath
  ? {analysisMetadataPath:contract.analysisMetadataPath,analysisStarter:isNativeAnalysis(contract)}
  : {};
}
export const isInterpretationPlanning=c=>c.nativeTaskKind==='INTERPRETATION_PLANNING';
export const validatesOpenCodeArtifact=c=>c.engineType==='OPENCODE'
 &&(isInterpretationPlanning(c)&&['interpretation.v1','interpretation.v2','interpretation.v3'].includes(c.nodeArtifactContract)
    ||c.nativeTaskKind==='GENERIC'&&['asset-search.v1','asset-selection.v1','catalog-selection.v1','parameter-binding.v1'].includes(c.nodeArtifactContract));

const PLAN_SUBMIT_DESCRIPTION='Call this after saving output/interpretation_plan.json to submit it for Runtime validation. '
 +'The host already created the delivery manifest; leave it alone. Use the successful write receipt as verification. '
 +'No shell commands, execution tests or business tool calls are required before submission.';
const PARAMETER_ARTIFACT=nodeArtifactPaths['parameter-binding.v1'];
const PARAMETER_SUBMIT_DESCRIPTION='Call this after saving '+PARAMETER_ARTIFACT+' with the Native editor. '
 +'This is relative to /workspace. The host validates the actual JSON and already created the delivery manifest. No shell commands are required.';
const EDITOR_LIMIT_GUIDANCE=' Each old_text or new_text field is limited to '
 +NATIVE_EDITOR_TEXT_LIMIT+' UTF-16 code units. For longer artifacts, use multiple bounded edits.';
// Native write and edit share the editor grant. Narrow only the advertised
// function set of Java-designated analysis turns, never the message history.
export function restrictAnalysisModelTools(contract,request){
 if(contract.engineType!=='OPENCODE'||!isNativeAnalysis(contract)||contract.openCodeStudio||
    contract.openCodeWritePolicy?.disableNativeWrite!==true)return;
 const isWrite=t=>t?.type==='function'&&(t.function?.name??t.name)==='write';
 if(Array.isArray(request.tools))request.tools=request.tools.filter(t=>!isWrite(t));
 const choice=request.tool_choice;
 if(isWrite(choice))request.tool_choice='auto';
 else if(choice?.type==='allowed_tools'){
  const allowed=choice.allowed_tools??choice;
  if(Array.isArray(allowed.tools)){
   allowed.tools=allowed.tools.filter(t=>!isWrite(t));
   if(!allowed.tools.length)throw Object.assign(Error('No permitted tools in requested selection'),{status:403});
  }
 }
 if(Array.isArray(request.tools)&&!request.tools.length){
  delete request.tools;
  delete request.tool_choice;
  delete request.parallel_tool_calls;
 }
}

export function restrictPlanningModelTools(contract,request,executionTool){
 const parameterBinding=contract.nodeArtifactContract==='parameter-binding.v1';
 if(contract.engineType==='OPENCODE'||(!isInterpretationPlanning(contract)&&!parameterBinding)||!Array.isArray(request.tools))return;
 const allowed=new Set(contract.toolPermissions);
 if(parameterBinding)allowed.delete('run_commands');
 if(executionTool){allowed.delete("submit_and_exit");allowed.add(executionTool);}
 const functionName=tool=>tool?.type==='function'?(tool.function?.name??tool.name):undefined;
 request.tools=request.tools.filter(tool=>allowed.has(functionName(tool))).map(tool=>{
  const name=functionName(tool);
  const definition=tool.function??tool;
  let scoped;
  if(name==='submit_and_exit')scoped={...definition,description:parameterBinding?PARAMETER_SUBMIT_DESCRIPTION:PLAN_SUBMIT_DESCRIPTION};
  else if(name==='editor')scoped={...definition,description:(definition.description??'')
   +(parameterBinding?' Write the parameter JSON directly to '+PARAMETER_ARTIFACT+' relative to /workspace.'
     :' Write the interpretation JSON directly.')+EDITOR_LIMIT_GUIDANCE,
   ...(definition.parameters?{parameters:nativeEditorSchema(definition.parameters)}:{})};
  else return tool;
  return tool.function?{...tool,function:scoped}:scoped;
 });
 if(typeof request.tool_choice==='object'&&request.tool_choice!==null&&!allowed.has(functionName(request.tool_choice)))
  request.tool_choice='auto';
}
export function compactPlanningReadHistory(contract,request,draftExists){
 if(contract.engineType==='OPENCODE'||!Array.isArray(request.messages))return;
 const frozenInput='input/data/0/planning-context.json';
 const inWorkspace=(actual,expected)=>actual===expected||actual==='/workspace/'+expected;
 const reads=new Map();
 let draftWrite=-1;
 for(const [index,message] of request.messages.entries()){
  if(message.role!=='assistant')continue;
  for(const call of message.tool_calls??[]){
   const name=call.function?.name;
   if(name!=='editor'&&name!=='read_files')continue;
   let args;
   try{args=JSON.parse(call.function.arguments);}catch{continue;}
   if(draftExists&&name==='editor'&&inWorkspace(args?.path,interpretationPlanArtifact.path))draftWrite=index;
   if(name==='read_files'&&args?.files?.length===1&&inWorkspace(args.files[0]?.path,frozenInput)){
    const {start_line,end_line}=args.files[0];
    reads.set(call.id,JSON.stringify([start_line,end_line]));
   }
  }
 }
 const latestByRange=new Map();
 for(let index=request.messages.length-1;index>=0;index--){
  const message=request.messages[index];
  if(message.role!=='tool')continue;
  const range=reads.get(message.tool_call_id);
  if(range===undefined)continue;
  const parts=Array.isArray(message.content);
  const value=parts&&message.content.every(part=>part.type==='text'&&typeof part.text==='string')
   ?message.content.map(part=>part.text).join('\n'):message.content;
  if(typeof value!=='string'||value.length<=4096)continue;
  const later=latestByRange.get(range);
  if(later===undefined)latestByRange.set(range,value);
  const superseded=index<draftWrite;
  if(!superseded&&later!==value)continue;
  const summary=superseded?'The frozen planning context was read before the current plan draft was written. '
   +'Its immutable contents remain available at '+frozenInput+'. Use the draft and editor receipt to submit. '
   +'Read the frozen input again if a Runtime validation issue requires it.'
   :'The same frozen planning input read is included in a more recent tool result.';
  request.messages[index]={...message,content:parts?[{type:'text',text:summary}]:summary};
 }
}
export function matchesPlanningSubmission(submission,session,events){
 const context=submission?.nativeContext;
 if(submission?.verified!==true||!session.taskId||!session.nativeSessionId||!session.epoch
    ||!['running','awaiting_permission'].includes(session.status)
    ||context?.epoch!==session.epoch||context?.nativeSessionId!==session.nativeSessionId
    ||typeof context.nativeToolCallId!=='string'||!context.nativeToolCallId)return false;
 const invocation=events.findLast(event=>event.sessionId===session.sessionId&&event.taskId===session.taskId
    &&event.epoch===session.epoch&&['tool.started','tool.completed','tool.failed'].includes(event.eventType)
    &&event.payload?.toolName==='submit_and_exit'
    &&event.payload.toolCallId===context.nativeToolCallId);
 return invocation?.eventType==='tool.started';
}
export function verifyContract(token,key,now=Date.now(),{allowExpired=false}={}){
 const fail=()=>{throw Object.assign(Error('Invalid or expired task identity'),{status:401});};
 if(typeof token!=='string'||token.length>16384)return fail();
 const parts=token.split('.');if(parts.length!==2)return fail();
 const expected=createHmac('sha256',key).update(parts[0]).digest(),actual=Buffer.from(parts[1],'base64url');
 if(actual.length!==expected.length||!timingSafeEqual(actual,expected))return fail();
 let c;try{c=JSON.parse(Buffer.from(parts[0],'base64url').toString());}catch{return fail();}
 if(![1,2].includes(c.version)||!['tenantId','userId','taskId','sessionId','workspaceRef','modelProfile'].every(k=>typeof c[k]==='string'&&identifier.test(c[k])))return fail();
 if(c.engineType!==undefined&&(!['CLINE','OPENCODE'].includes(c.engineType)||c.version!==2))return fail();
 if(c.openCodeWritePolicy!==undefined){
  const p=c.openCodeWritePolicy;
  if(!p||c.engineType!=='OPENCODE'||!isNativeAnalysis(c)||c.openCodeStudio||
     Object.keys(p).sort().join(',')!=='disableNativeWrite,enableChunkWrite,recommendedChunkTokens'||
     typeof p.disableNativeWrite!=='boolean'||typeof p.enableChunkWrite!=='boolean'||
     (p.disableNativeWrite&&!p.enableChunkWrite)||!Number.isSafeInteger(p.recommendedChunkTokens)||
     p.recommendedChunkTokens<1||p.recommendedChunkTokens>16384)return fail();
 }
 if(c.openCodeOciShell!==undefined&&(c.openCodeOciShell!==true||c.engineType!=='OPENCODE'
     ||!c.toolPermissions?.includes('python_execute')||c.nodeArtifactContract||c.openCodeStudio
     ||isInterpretationPlanning(c)))return fail();
 if(c.openCodeAttachments!==undefined&&(c.openCodeAttachments!==true||c.engineType!=='OPENCODE'
     ||c.nativeTaskKind!=='GENERIC'||c.nodeArtifactContract))return fail();
 if(c.openCodeStudio!==undefined&&(c.engineType!=='OPENCODE'||!c.studioBudget||!['SQL','PYTHON'].includes(c.openCodeStudio)
     ||c.toolPermissions?.includes('python_execute')))return fail();
 if(c.engineType==='OPENCODE'&&c.studioBudget&&!c.openCodeStudio)return fail();
 if(c.engineType==='OPENCODE'&&(!c.s3||!c.runtimeModel||c.dataPermissions?.length||c.runtimeTools!==undefined&&(!Array.isArray(c.runtimeTools)||c.runtimeTools.some(tool=>!allowsOpenCodeRuntimeTool(c,tool)))
     ||c.runtimeTools?.length&&(isInterpretationPlanning(c)||c.nodeArtifactContract)
     ||c.resumeArtifactSession||c.publishedAnalysisProgram
     ||!Array.isArray(c.toolPermissions)
     ||!c.toolPermissions.every(tool=>['read_files','search_codebase','editor','apply_patch','skills','python_execute'].includes(tool))))return fail();
 if(c.version===2){
  if(c.modelAttemptId!==undefined&&(typeof c.modelAttemptId!=='string'||!/^[A-Za-z0-9_-]{1,128}$/.test(c.modelAttemptId)))return fail();
  if(c.runtimeModel!==undefined){const m=c.runtimeModel;if(!m||Array.isArray(m)||Object.keys(m).sort().join(',')!=='logicalName,providerModel'||!['logicalName','providerModel'].every(k=>typeof m[k]==='string'&&m[k].length>0&&m[k].length<=256&&!/[\x00-\x1f]/.test(m[k]))||c.modelProfile!==runtimeModelProfile(m))return fail();}
  if(c.runtimeTools!==undefined&&(!Array.isArray(c.runtimeTools)||!c.runtimeTools.every(t=>['web_search','web_fetch','web_download','document_search','agent_skill_read','workspace_metadata','workspace_validate','execute_published_template',...openCodeResourceTools].includes(t))))return fail();
  const b=c.deliveryBinding;
  if(c.runtimeProfile!=='native-python-silo-v1'||!b||Array.isArray(b)||typeof b!=='object'
     ||Object.keys(b).sort().join(',')!=='inputSnapshotVersion,runId,taskId,tenantId'
     ||b.taskId!==c.taskId||b.tenantId!==c.tenantId||typeof b.runId!=='string'||!identifier.test(b.runId)
     ||typeof b.inputSnapshotVersion!=='string'||!b.inputSnapshotVersion||b.inputSnapshotVersion.length>512
     ||/[\x00-\x1f]/.test(b.inputSnapshotVersion))return fail();
  if(c.studioBudget!==undefined&&(!c.studioBudget||Object.keys(c.studioBudget).sort().join(',')!=='modelCalls,modelTokens'
      ||Object.values(c.studioBudget).some(v=>!Number.isSafeInteger(v)||v< -1)
      ||!Array.isArray(c.toolPermissions)||c.toolPermissions.includes('run_commands')))return fail();
  if(c.runtimeTools?.some(t=>t==='workspace_metadata'||t==='workspace_validate')&&!c.studioBudget)return fail();
 }else if(c.runtimeProfile!==undefined||c.deliveryBinding!==undefined||c.runtimeModel!==undefined||c.studioBudget!==undefined)return fail();
 if(c.analysisMetadataPath!==undefined&&(c.version!==2||!c.s3||c.studioBudget!==undefined
   ||typeof c.analysisMetadataPath!=='string'||!/^input\/data\/[0-9]{1,2}\/data-supply-manifest\.json$/.test(c.analysisMetadataPath)))return fail();
 if(c.publishedAnalysisProgram!==undefined){
  const program=c.publishedAnalysisProgram;
  if(c.version!==2||!c.s3||c.nativeTaskKind!=='DATA_ANALYSIS'||c.nodeArtifactContract!=='data-analysis.v1'
     ||!c.analysisMetadataPath||!program||Object.keys(program).sort().join(',')!=='path,sha256,size'
     ||typeof program.path!=='string'||!/^input\/data\/[0-9]{1,2}\/published-analysis-program\.json$/.test(program.path)
     ||typeof program.sha256!=='string'||!/^[a-f0-9]{64}$/.test(program.sha256)
     ||!Number.isSafeInteger(program.size)||program.size<1||program.size>2*1024*1024)return fail();
 }
 const flexibleReport=c.nativeTaskKind==='GENERIC'&&c.engineType==='OPENCODE'
   &&(c.openCodeOciShell===true&&c.openCodeReportRecovery===true&&c.openCodeReportResultRecovery===undefined
      ||Array.isArray(c.codingDeliveryTypes)&&c.codingDeliveryTypes.length===1&&c.codingDeliveryTypes[0]==='REPORT')
   &&c.deliveryRules?.length===1&&c.deliveryRules[0]?.directory==='output';
 if(c.nativeTaskKind!==undefined&&(c.version!==2||!c.s3||c.studioBudget!==undefined
    ||!['DATA_ANALYSIS','GENERIC','INTERPRETATION_PLANNING'].includes(c.nativeTaskKind)
    ||!flexibleReport&&(c.nativeTaskKind==='DATA_ANALYSIS')!==(c.deliveryRules!==undefined||c.nativeAnalysisText===true)))return fail();
 if(c.openCodeQuestions!==undefined&&(c.openCodeQuestions!==true||c.engineType!=='OPENCODE'
    ||c.nativeTaskKind!=='DATA_ANALYSIS'||!c.analysisMetadataPath||c.nodeArtifactContract||c.openCodeStudio))return fail();
 if(c.nativeAnalysisText!==undefined&&(c.nativeAnalysisText!==true||c.engineType!=='OPENCODE'
    ||c.nativeTaskKind!=='DATA_ANALYSIS'||!c.analysisMetadataPath||c.deliveryRules!==undefined
    ||c.nodeArtifactContract||c.composableReport||c.chartOutputMode))return fail();
 if(c.frozenReplay!==undefined&&(c.frozenReplay!==true||c.version!==2||!c.s3||c.nativeTaskKind!=='GENERIC'
    ||c.nodeArtifactContract||c.analysisMetadataPath||c.publishedAnalysisProgram||c.composableReport
    ||c.runtimeTools?.length||!Array.isArray(c.dataPermissions)||c.dataPermissions.length
    ||!Array.isArray(c.toolPermissions)
    ||c.toolPermissions.some(tool=>!['read_files','search_codebase','editor','apply_patch','run_commands','skills'].includes(tool))))return fail();
 if(c.deliveryRules!==undefined&&(!flexibleReport&&c.nativeTaskKind!=='DATA_ANALYSIS'||!validDeliveryRules(c.deliveryRules)))return fail();
 if(c.chartOutputMode!==undefined&&!["MARKDOWN_PNG","HTML_PNG","HTML_JS"].includes(c.chartOutputMode))return fail();
 if(c.openCodeReportRecovery!==undefined&&(c.openCodeReportRecovery!==true||c.engineType!=='OPENCODE'
    ||c.nativeTaskKind!=='GENERIC'||c.nodeArtifactContract||!c.chartOutputMode||c.codingDeliveryTypes))return fail();
 if(c.openCodeReportResultRecovery!==undefined&&(c.openCodeReportResultRecovery!==true||c.openCodeReportRecovery!==true))return fail();
 if(c.composableReport!==undefined&&(c.composableReport!==true||c.version!==2||!c.s3||c.studioBudget!==undefined||isInterpretationPlanning(c)))return fail();
 if(c.analysisDelivery!==undefined&&(c.nativeTaskKind!==undefined||!c.analysisMetadataPath||!['plain','visual'].includes(c.analysisDelivery)))return fail();
 if(c.analysisModelBudget!==undefined&&(!(isNativeAnalysis(c)||isInterpretationPlanning(c))||c.analysisModelBudget!==true))return fail();
 if(c.codingModelBudget!==undefined&&(!isNativeCoding(c)||c.codingModelBudget!==true))return fail();
 if(c.codingModelStageCalls!==undefined&&(c.codingModelBudget!==true||!Number.isSafeInteger(c.codingModelStageCalls)||c.codingModelStageCalls<1))return fail();
 if(c.codingDeliveryTypes!==undefined&&(!isNativeCoding(c)||!c.s3||!Array.isArray(c.codingDeliveryTypes)
    ||!c.codingDeliveryTypes.length||new Set(c.codingDeliveryTypes).size!==c.codingDeliveryTypes.length
    ||!c.codingDeliveryTypes.every(type=>['SOURCE','REPORT','RESULT','CHART','TEST','AUXILIARY'].includes(type))))return fail();
 if(c.executionPhaseSupported!==undefined&&(c.executionPhaseSupported!==true||!isInterpretationPlanning(c)))return fail();
 const completedOpenCodeArtifact=validatesOpenCodeArtifact(c);
 if(completedOpenCodeArtifact&&(!Array.isArray(c.toolPermissions)
    ||c.toolPermissions.some(tool=>!['read_files','search_codebase','editor','apply_patch','skills'].includes(tool))
    ||c.runtimeTools?.length))return fail();
 if(c.nodeArtifactContract!==undefined&&(!c.s3||c.version!==2||c.executionPhaseSupported
    ||!Array.isArray(c.toolPermissions)||(!completedOpenCodeArtifact&&!c.toolPermissions.includes('submit_and_exit'))
    ||!(isInterpretationPlanning(c)?['interpretation.v1','interpretation.v2','interpretation.v3'].includes(c.nodeArtifactContract):c.nativeTaskKind==='DATA_ANALYSIS'
       ?c.nodeArtifactContract==='data-analysis.v1':c.nativeTaskKind==='GENERIC'
       &&['catalog-selection.v1','asset-selection.v1','asset-search.v1','parameter-binding.v1'].includes(c.nodeArtifactContract))))return fail();
 if(c.resumeArtifactSession!==undefined&&(!c.nodeArtifactContract||typeof c.resumeArtifactSession!=='string'
    ||!identifier.test(c.resumeArtifactSession)||c.resumeArtifactSession===c.sessionId))return fail();
 if(c.resumeCodingSession!==undefined&&(!isNativeCoding(c)||!c.s3||c.runtimeTools?.length||c.dataPermissions?.length
    ||typeof c.resumeCodingSession!=='string'||!identifier.test(c.resumeCodingSession)||c.resumeCodingSession===c.sessionId
    ||!Array.isArray(c.toolPermissions)||!c.toolPermissions.every(t=>['read_files','search_codebase','editor','apply_patch','skills',
        c.engineType==='OPENCODE'?'python_execute':'run_commands'].includes(t))))return fail();
 if(c.openCodeDialogReplacesTask!==undefined&&(c.engineType!=='OPENCODE'
    ||!c.continueCodingSession||!Array.isArray(c.toolPermissions)||c.toolPermissions.length
    ||typeof c.openCodeDialogReplacesTask!=='string'||!identifier.test(c.openCodeDialogReplacesTask)
    ||c.openCodeDialogReplacesTask===c.taskId))return fail();
 if(c.resumeCodingBudget!==undefined&&(c.resumeCodingBudget!==true||!c.resumeCodingSession||c.codingModelBudget!==true))return fail();
 if(c.continuationInputSha256!==undefined&&(!c.s3||!(isNativeCoding(c)||isLocalAnalysisContinuationSource(c))
    ||!/^[a-f0-9]{64}$/.test(c.continuationInputSha256)))return fail();
 if(c.siloRecoverySha256!==undefined&&(c.engineType!=='OPENCODE'||!c.continueCodingSession
    ||typeof c.siloRecoverySha256!=='string'||!/^[a-f0-9]{64}$/.test(c.siloRecoverySha256)))return fail();
 if(c.continueCodingSession!==undefined&&(!isNativeCoding(c)||!c.continuationInputSha256||c.resumeCodingSession||c.resumeArtifactSession
    ||c.nodeArtifactContract||c.publishedAnalysisProgram||c.runtimeTools?.length||c.dataPermissions?.length
    ||typeof c.continueCodingSession!=='string'||!identifier.test(c.continueCodingSession)||c.continueCodingSession===c.sessionId
    ||!Array.isArray(c.toolPermissions)||!c.toolPermissions.every(t=>['read_files','search_codebase','editor','apply_patch','skills',
        c.engineType==='OPENCODE'?'python_execute':'run_commands'].includes(t))))return fail();
 if(isInterpretationPlanning(c)&&(c.analysisModelBudget!==true
     ||c.analysisMetadataPath!==undefined||c.runtimeTools?.length||c.dataPermissions?.length
     ||!Array.isArray(c.toolPermissions)
     ||!c.toolPermissions.every(t=>['read_files','search_codebase','editor','apply_patch','skills','submit_and_exit'].includes(t))))return fail();
 if(c.userManagedDeadline!==undefined&&(c.userManagedDeadline!==true||c.version!==2||!c.s3
     ||c.studioBudget!==undefined&&(c.studioBudget.modelCalls!==-1||c.studioBudget.modelTokens!==-1)
     ||c.expiresAt!==USER_MANAGED_DEADLINE))return fail();
 if(!Number.isSafeInteger(c.expiresAt)||hasTaskDeadline(c)&&(!allowExpired&&c.expiresAt<=now||c.expiresAt>now+86400000))return fail();
 if(!Array.isArray(c.toolPermissions)||!c.toolPermissions.every(x=>typeof x==='string'&&x.length<128)||!Array.isArray(c.dataPermissions)||!c.dataPermissions.every(x=>typeof x==='string'&&identifier.test(x)))return fail();
 if(c.networkPolicy!=='broker-only'||!c.budgetPolicy||c.budgetPolicy.status!=='DEFERRED_STAGE_2_REVIEW')return fail();
 return c;
}
export function sameOwner(a,b){return a.tenantId===b.tenantId&&a.userId===b.userId&&a.taskId===b.taskId&&a.sessionId===b.sessionId;}
export function holdsCapacity(record){
 if(record.workerState==='STOPPED')return false;
 if(record.workerState==='RECOVERABLE')return !record.stopProof;
 if(record.workerState==='START_FAILED')return !!record.provisioningAttempted&&!record.stopProof;
 return true;
}
export function authorizeSession(contract,record,allowRevoked=false){
 if(!record||!sameOwner(contract,record.contract))throw Object.assign(Error('Session not found'),{status:404});
 if(record.contractHash!==contractHash(contract))throw Object.assign(Error('Task contract changed'),{status:409});
 if(record.revoked&&!allowRevoked)throw Object.assign(Error('Task revoked'),{status:403});
 return record;
}
