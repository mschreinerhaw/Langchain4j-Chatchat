import test from 'node:test';
import assert from 'node:assert/strict';
import {EventEmitter} from 'node:events';
import {createHash} from 'node:crypto';
import {mkdtempSync,rmSync,readFileSync} from 'node:fs';
import {join} from 'node:path';
import {tmpdir} from 'node:os';
import {argumentIssue,observeResource,resourceChannel} from '../src/opencode-analysis/resource-receipts.mjs';

const inputSchema={type:'object',required:['pageSize'],properties:{
  pageSize:{type:'integer',minimum:1,maximum:17},notes:{type:'string'}}};

test('rejection evidence follows the granted schema without reflecting other inputs',()=>{
  assert.equal(argumentIssue(inputSchema,{pageSize:17}),undefined);
  assert.equal(argumentIssue(inputSchema,{pageSize:0}).minimum,1);
  assert.equal(argumentIssue(inputSchema,{}).expected,'required');
  assert.equal(argumentIssue(inputSchema,{pageSize:'private'}).actual,undefined);
  assert.equal(argumentIssue(inputSchema,{pageSize:1.5}).expected,'integer');
});

test('only a scoped, failed RPC with a proven violation gets an MCP error',()=>{
  const dir=mkdtempSync(join(tmpdir(),'schema-'));
  const c=resourceChannel(join(dir,'config'),process.getgid?.()??0,['sample']);
  try{
    function exchange(status,call,tools){
      const req=new EventEmitter(),up=new EventEmitter(),reply=new EventEmitter();
      observeResource(c.key,req,up);
      req.emit('data',Buffer.from(JSON.stringify(call)));
      req.emit('end');
      reply.statusCode=status;
      up.emit('response',reply);
      reply.emit('data',Buffer.from(JSON.stringify({result:{tools}})));
      reply.emit('end');
      return reply.runtimeRejection;
    }
    const call={id:7,method:'tools/call',params:{name:'sample',arguments:{notes:'private',pageSize:19}}};
    assert.equal(exchange(400,call),undefined);
    exchange(200,{method:'tools/list'},[{name:'sample',inputSchema}]);
    const raw=exchange(400,call);
    assert.ok(!raw.includes('private'));
    const {id,result}=JSON.parse(raw);
    if(process.getuid?.()===0){
      const receipt=JSON.parse(readFileSync(join(dir,'config.resource-receipts'))).receipts.at(-1);
      const hash=s=>createHash('sha256').update(s).digest('hex');
      assert.equal(receipt.sha256,hash('{"result":{}}'));
      assert.equal(receipt.projectedSha256,hash(raw));
      assert.equal(receipt.outcome,'INVALID_ARGUMENT');
    }
    assert.equal(id,7);
    assert.equal(result.isError,true);
    assert.equal(JSON.parse(result.content[0].text).issue.maximum,17);
    for(const status of [200,401,403,409,500])assert.equal(exchange(status,call),undefined);
    call.params.arguments.pageSize=17;
    assert.equal(exchange(400,call),undefined);
    exchange(200,{method:'tools/list'},[]);
    call.params.arguments.pageSize=19;
    assert.equal(exchange(400,call),undefined);
  }finally{c.close();rmSync(dir,{recursive:true,force:true});}
});
