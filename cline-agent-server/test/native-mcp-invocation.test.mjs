import test from 'node:test';
import assert from 'node:assert/strict';
import {matchNativeMcpInvocation,persistExecutionIntent,hasMatchingExecutionIntent} from '../src/native-mcp-invocation.mjs';
import {mkdtempSync,readFileSync,rmSync} from 'node:fs';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

const active={status:'running',sessionId:'worker-session',nativeSessionId:'core',epoch:'epoch',taskId:'round'};
const context={nativeToolCallId:'provider-tool',nativeSessionId:'core',epoch:'epoch'};
const event={eventType:'tool.started',sessionId:'worker-session',epoch:'epoch',taskId:'round',eventId:'7',
 payload:{toolName:'tenant_data__lookup',toolCallId:'provider-tool',input:{b:2,a:1}}};

test('uses the active native tool event identity and canonical tool arguments',()=>{
 const result=matchNativeMcpInvocation(context,active,[event],'lookup',{a:1,b:2});
 assert.equal(result.toolCallId,'provider-tool');
 assert.equal(result.coreSessionId,'core');
 assert.equal(result.roundId,'round');
 assert.equal(result.sourceEventId,'7');
 assert.match(result.argumentsSha256,/^[a-f0-9]{64}$/);
});

test('rejects supplied identities, arguments or events outside the live native invocation',()=>{
 for(const state of [{...active,taskId:'previous-round'},{...active,epoch:'previous-epoch'},
  {...active,sessionId:'other-worker'},{...active,status:'turn_completed'}]){
  assert.equal(matchNativeMcpInvocation(context,state,[event],'lookup',{a:1,b:2}),null);
 }
 assert.equal(matchNativeMcpInvocation({...context,nativeToolCallId:'runtime-step'},active,[event],'lookup',{a:1,b:2}),null);
 assert.equal(matchNativeMcpInvocation(context,active,[event],'lookup',{a:3,b:2}),null);
 assert.equal(matchNativeMcpInvocation(context,active,[event],'different',{a:1,b:2}),null);
 assert.equal(matchNativeMcpInvocation(context,active,[{...event,eventType:'tool.completed'}],'lookup',{a:1,b:2}),null);
});

test('an existing dispatch intent blocks another external execution when the outcome is unknown',
 {skip:process.platform==='win32'},t=>{
 const root=mkdtempSync(join(tmpdir(),'native-intent-'));
 t.after(()=>rmSync(root,{recursive:true,force:true}));
 const file=join(root,'execution-mcp','receipt.intent');
 const hash='a'.repeat(64);
 persistExecutionIntent(file,hash);
 assert.throws(()=>persistExecutionIntent(file,'b'.repeat(64)),{code:'EEXIST'});
 assert.equal(hasMatchingExecutionIntent(file,hash),true);
 assert.throws(()=>hasMatchingExecutionIntent(file,'b'.repeat(64)),{status:409});
 assert.equal(hasMatchingExecutionIntent(join(root,'execution-mcp','new.intent'),hash),false);
 assert.equal(readFileSync(file,'utf8'),hash);
});
