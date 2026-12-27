import assert from 'node:assert/strict';
import {EventEmitter} from 'node:events';
import {mkdtempSync,readFileSync,readdirSync,rmSync} from 'node:fs';
import test from 'node:test';
import {bindParameters,captureRequest,monitorReply,observer} from '../src/parameter-gateway.mjs';

test('stream diagnostics separate empty arguments from a truncated parallel call',()=>{
  const seen=[];
  const parser=observer((item,state)=>seen.push([item.id,state]));
  const data=Buffer.from('data: '+JSON.stringify({choices:[{index:0,finish_reason:'length',delta:{tool_calls:[
    {id:'a',index:0,function:{name:'write',arguments:'{"content":"分析'}},
    {id:'b',index:1,function:{name:'edit',arguments:'{}'}}
  ]}}]})+'\n\ndata: [DONE]\n\n');
  for(const byte of data)parser.push(Buffer.from([byte]));
  parser.end();
  assert.deepEqual(seen,[['a','TRUNCATED'],['b','EMPTY_OBJECT']]);
});

test('legacy parameter modes only observe, preserving wire bytes and storing no draft', {skip:process.getuid?.()!==0},()=>{
  const root=mkdtempSync('/tmp/monitor-only-');
  try{
    for(const mode of ['monitor','checkpoint','assist']){
      const base=root+'/'+mode;
      const binding=bindParameters(base,'s',4096,mode);
      try{
        const wire=Buffer.from(JSON.stringify({stream:true,tools:[{type:'function',function:{name:'write',parameters:{required:['path','content']}}}],messages:[{role:'user',content:'test'}]},null,2));
        for(let i=0;i<2;i++){
          const request=new EventEmitter();
          request.headers={};
          request.url='/model/v1/chat/completions';
          const reply=new EventEmitter();
          reply.statusCode=200;
          reply.headers={'content-type':'text/event-stream'};
          let sent;
          assert.ok(captureRequest(request,binding.key,(ctx,length)=>{
            assert.equal(length,wire.length);
            monitorReply(ctx,reply);
            return {end(bytes){sent=bytes;}};
          }));
          request.emit('data',wire);request.emit('end');
          assert.deepEqual(sent,wire);
          reply.emit('data',Buffer.from('data: '+JSON.stringify({choices:[{finish_reason:'length',delta:{tool_calls:[{id:'a',function:{name:'write',arguments:'{"path":"work/x","content":"private-content'}}]}}]})+'\n\ndata: [DONE]\n\n'));
          reply.emit('end');
        }
        assert.deepEqual(readdirSync(base+'.args'),['audit.jsonl']);
        const log=readFileSync(base+'.args/audit.jsonl','utf8');
        assert.match(log,/TRUNCATED/);
        assert.doesNotMatch(log,/private-content/);
      }finally{binding.close();}
    }
  }finally{rmSync(root,{recursive:true,force:true});}
});
