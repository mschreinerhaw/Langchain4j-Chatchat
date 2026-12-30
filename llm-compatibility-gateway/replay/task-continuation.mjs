// Only loopback, no client tools. Never interpret the captured argument values.
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {once} from 'node:events';
import {proxy} from '../dist/server/proxy.js';
import {modelSchema,serviceSchema} from '../dist/server/config.js';
import {wire} from './fixtures.mjs';
import {workbook} from './workbook.mjs';
import {declarations} from './business.mjs';

const leads=['I will inspect the workbook and its columns:\n\n',
  '正在读取“季度报表（汇总）”中的明细：\r\n  ',
  'I will check the results.\n'];
export async function continueTask(protocol,tools,steps,seed=0,archive){
  let requests=0,results=0,serverError;
  const ids=new Set(),messages=structuredClone(archive?.start??[{role:'user',content:'Offline task'}]);
  const final=archive?.final??'Offline task complete';
  const server=createServer(async(req,res)=>{
    try{
      let body='';
      for await(const chunk of req)body+=chunk;
      const request=JSON.parse(body);
      assert.deepEqual(request.messages,messages);
      assert.deepEqual(request.tools,tools);
      const index=requests++;
      assert.ok(index<=steps.length);
      const reply=index<steps.length?steps[index].text:final;
      res.writeHead(200,{'content-type':'text/event-stream'});
      res.end(wire({raw:reply},seed+index+1));
    }catch(e){serverError=e;res.writeHead(400);res.end();}
  });
  server.listen(0,'127.0.0.1');await once(server,'listening');
  const service=serviceSchema.parse({name:'mock',id:'mock',origin:'http://127.0.0.1:'+server.address().port});
  const model=modelSchema.parse({alias:'deepseek-v4-flash',upstream:'fixture',service:'mock',processingMode:'CUSTOM',protocol});
  try{
    for(let i=0;i<=steps.length;i++){
      let content='',end,done=false;
      const calls=[];
      await proxy({body:{messages,stream:true,model:model.alias,tools},service,model,metrics:{},
        signal:AbortSignal.timeout(5000),writer:{start(){},async write(event){
          for(const line of event.split('\n').filter(l=>l.startsWith('data:'))){
            const data=line.slice(5).trim();
            if(data==='[DONE]'){done=true;continue;}
            for(const choice of JSON.parse(data).choices){
              const {delta}=choice;
              content+=delta.content??'';
              if(choice.finish_reason)end=choice.finish_reason;
              for(const {index,...c} of delta.tool_calls??[]){
                assert.ok(c.id&&!ids.has(c.id));ids.add(c.id);calls.push(c);
              }
            }
          }
        }}});
      assert.ok(done);assert.equal(requests,i+1);
      if(i===steps.length){
        assert.equal(end,'stop');assert.equal(calls.length,0);assert.equal(content,final);
        return {requests,results};
      }
      assert.equal(end,'tool_calls');
      assert.deepEqual(calls.map(c=>({name:c.function.name,arguments:JSON.parse(c.function.arguments)})),steps[i].expected);
      assert.equal(content.trim(),steps[i].lead??steps[i].text.split('<tool_call>')[0].trim());
      messages.push({role:'assistant',content,tool_calls:calls});
      for(const [j,c] of calls.entries()){
        results++;
        messages.push({role:'tool',tool_call_id:c.id,content:steps[i].results?.[j]??'offline receipt '+results});
      }
    }
  }catch(e){
    if(serverError||e.code!=='upstream_protocol_error')throw Error('Task assertion failed on turn '+requests+' '+(serverError??e).stack?.split('\n').find(line=>line.includes('task-continuation.mjs')));
    return {requests,results,error:e.message.match(/\[([\w-]+)\]/)?.[1]??e.code};
  }finally{server.closeAllConnections();server.close();}
}
if(import.meta.main){
  // Build fixtures only. No workbook code or model-supplied commands run here.
  const history=[],calls=[],steps=[];
  for(let n=1;n<=3;n++){
    const block=workbook('qwen-json',n,history);
    const call=JSON.parse(block.slice('<tool_call>'.length,-'</tool_call>'.length));
    calls.push([call.name,call.arguments]);
    const id='fixture'+n;
    history.push({role:'assistant',tool_calls:[{id,function:{name:call.name,arguments:JSON.stringify(call.arguments)}}]},
      {role:'tool',tool_call_id:id,content:'offline'});
    steps.push({text:leads[n-1]+block,expected:[call]});
  }
  for(const tools of ['field-auto','adaptive']){
    const result=await continueTask({tools,allowToolText:true},declarations(calls),steps);
    console.log(JSON.stringify({tools,...result}));
    if(!process.argv.includes('--baseline'))assert.deepEqual(result,{requests:4,results:3});
  }
}
