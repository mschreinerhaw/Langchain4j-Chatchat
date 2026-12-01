import {createHash,createHmac,timingSafeEqual} from 'node:crypto';

export const executionMcpTool = 'authorized_business_operation';
const sha256 = /^[a-f0-9]{64}$/;
const identifier = /^[A-Za-z0-9][A-Za-z0-9_.:-]{0,159}$/;
const fields = 'businessTaskId,catalogSha256,catalogVersion,checkpointId,coreSessionId,epoch,expiresAt,fenceToken,gatewaySessionId,nativeTaskId,planSha256,planningRoundId,runId,schemaVersion,tenantId';

export function executionCheckpointId(receipt) {
 return createHash('sha256').update(JSON.stringify([
  receipt.taskId, receipt.sessionId, receipt.turn.sessionId, receipt.turn.nativeSessionId,
  receipt.turn.epoch, receipt.turn.taskId, receipt.deliveryVersion, receipt.sha256
 ])).digest('hex');
}

export function verifyExecutionPhase(token, key, record, now=Date.now()) {
 const invalid = () => Object.assign(Error('Invalid or expired execution phase contract'), {status:401});
 if(typeof token!=='string'||token.length>4096||!/^[A-Za-z0-9_-]+\.[A-Za-z0-9_-]{43}$/.test(token))throw invalid();
 const [encoded,signature]=token.split('.');
 const expected=createHmac('sha256',key).update(encoded).digest();
 const supplied=Buffer.from(signature,'base64url');
 if(!timingSafeEqual(supplied,expected)||supplied.toString('base64url')!==signature)throw invalid();
 let phase;
 try{phase=JSON.parse(Buffer.from(encoded,'base64url').toString('utf8'));}catch{throw invalid();}
 const parent=record.contract, delivery=parent.deliveryBinding, receipt=record.planCheckpoint?.receipt;
 if(!phase||Object.keys(phase).sort().join(',')!==fields||phase.schemaVersion!=='native_execution_phase.v1'
    ||![phase.businessTaskId,phase.catalogVersion,phase.fenceToken].every(value=>typeof value==='string'&&identifier.test(value))
    ||![phase.catalogSha256,phase.checkpointId,phase.planSha256].every(value=>typeof value==='string'&&sha256.test(value))
    ||!Number.isSafeInteger(phase.expiresAt)||phase.expiresAt<=now||phase.expiresAt>parent.expiresAt
    ||!delivery||!receipt||phase.tenantId!==parent.tenantId||phase.nativeTaskId!==parent.taskId
    ||phase.gatewaySessionId!==parent.sessionId||phase.runId!==delivery.runId
    ||phase.planSha256!==receipt.sha256||phase.checkpointId!==executionCheckpointId(receipt)
    ||phase.coreSessionId!==receipt.turn.nativeSessionId||phase.epoch!==receipt.turn.epoch
    ||phase.planningRoundId!==receipt.turn.taskId
    ||parent.modelAttemptId!==parent.taskId+'-fence-'+phase.fenceToken)throw invalid();
 return phase;
}

export function executionPrompt(phase) {
 return 'Runtime accepted your saved plan in output/interpretation_plan.json. Continue the original user task in this same conversation. '
  +'Use '+executionMcpTool+' to discover only the authorized catalog. '
  +'First use operation discover with an empty input object, then use discover with input containing the chosen tool and its arguments. '
  +'When a result requires selecting an asset, use the same discovery tool with stage template and filters.assetIds containing exactly one asset ID from that result. '
  +'For an authorized read-only SSH template returned for that asset, use execute with assetReceiptId, templateReceiptId, assetId, templateId and parameters. '
  +'Use the two catalogReceiptId values from the actual results. If the tool reports an authorization or confirmation barrier, report it. '
  +'Choose the next action after reading actual tool results. Cite returned evidence references for each material finding. '
  +'If a capability is unavailable, report the limitation. Catalog version: '+phase.catalogVersion+'.';
}

export function executionToolSpecification() {
 return {name:executionMcpTool,description:'Discover authorized assets and published templates or execute a read-only SSH template using the returned asset and template receipts.',
  inputSchema:{type:'object',additionalProperties:false,required:['operation','input'],properties:{
   operation:{type:'string',enum:['discover','execute']},
   input:{type:'object',additionalProperties:false,
    description:'Use {} to list capabilities. For a query, set tool and arguments. Runtime sets the authorized catalog mode.',
    properties:{tool:{type:'string',description:'Exact capability tool name returned by the authorized list.'},
     arguments:{type:'object',description:'Parameters described by the selected discovery capability, such as stage and filters.'},
     assetReceiptId:{type:'string'},templateReceiptId:{type:'string'},assetId:{type:'string'},templateId:{type:'string'},
     parameters:{type:'object',description:'Only the selected template schema fields.'}}}
  }}};
}

export function matchesExecutionRound(execution,native) {
 return !!execution?.roundId&&native.sessionId===execution.workerSessionId
  &&native.nativeSessionId===execution.phase.coreSessionId&&native.epoch===execution.phase.epoch
  &&native.taskId===execution.roundId;
}
