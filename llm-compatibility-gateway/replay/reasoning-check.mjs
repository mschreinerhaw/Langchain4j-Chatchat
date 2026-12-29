// Fully local diagnostic suite. Never call a model or dispatch a tool.
import assert from 'node:assert/strict';
import {createServer} from 'node:http';
import {once} from 'node:events';
import {modelSchema,serviceSchema} from '../dist/server/config.js';
import {diagnose} from '../dist/server/diagnostics.js';
import {proxy} from '../dist/server/proxy.js';
const echo={id:'real-id',type:'function',function:{name:'gateway_echo',arguments:'{"value":"gateway-check"}'}};
let receipts=0, scenario='normal';
const server=createServer(async(req,res)=>{
  if(req.method==='GET')return res.end('{"data":[]}');
  let raw='';
  for await(const part of req)raw+=part;
  const body=JSON.parse(raw);
  if(!body.messages[0].content){res.writeHead(400);return res.end('{"error":{"message":"invalid"}}');}
  const receipt=body.messages.find(m=>m.role==='tool'&&m.tool_call_id===echo.id);
  if(receipt)receipts++;
  const forced=body.tool_choice?.function;
  const limit=body.max_tokens??body.max_completion_tokens;
  const calls=forced?[structuredClone(echo)]:body.tools?.length===2?[echo,{...echo,id:'id2',function:{...echo.function,name:'gateway_check'}}]:[];
  const answer=receipt?.content??'OK';
  let content=limit?'pending':forced?null:body.response_format?(scenario==='normal'?'{"result":"OK"}':'unclosed'):'plan</think>'+answer;
  let reason=limit?'length':calls.length?'tool_calls':'stop';
  if(body.response_format&&scenario==='length'){reason='length';content='{"result":"OK"}';}
  if(forced&&scenario==='length')reason='length';
  if(forced&&scenario==='mixed')content='<think>pending';
  if(forced&&scenario==='schema')calls[0].function.arguments='{"bad":1}';
  if(forced&&scenario==='duplicate-key')calls[0].function.arguments='{"value":"bad","value":"gateway-check"}';
  if(forced&&scenario==='id')calls[0].id='';
  if(forced&&scenario==='duplicate')calls.push({...echo,id:'id3'});
  if(forced&&scenario==='partial')calls[0].function.arguments='{"value":';
  if(!body.stream){
    res.writeHead(200,{'content-type':'application/json'});
    return res.end(JSON.stringify({choices:[{index:0,message:{role:'assistant',content,...(body.response_format?{reasoning_content:'separate'}:{}),...(calls.length?{tool_calls:calls}:{})},finish_reason:reason}]}));
  }
  res.writeHead(200,{'content-type':'text/event-stream'});
  const send=(delta,finish_reason=null)=>res.write('data: '+JSON.stringify({choices:[{index:0,delta,finish_reason}]})+'\n\n');
  send({role:'assistant',content:''});
  if(content)send({content});
  for(const [index,c] of calls.entries()){
    send({tool_calls:[{...c,index,function:{...c.function,arguments:c.function.arguments.slice(0,4)}}]});
    send({tool_calls:[{index,function:{arguments:c.function.arguments.slice(4)}}]});
  }
  send({},reason);
  res.end(scenario==='eof'?'':'data: [DONE]\n\n');
});
server.listen(0,'127.0.0.1');await once(server,'listening');
const service=serviceSchema.parse({id:'mock',name:'mock',origin:'http://127.0.0.1:'+server.address().port});
const model=modelSchema.parse({alias:'offline',upstream:'fixture',service:'mock',processingMode:'CUSTOM',
  protocol:{tools:'adaptive',allowToolText:true,reasoning:'prefilled-think'}});
try{
  const findings=await diagnose(model,service,AbortSignal.timeout(15000),[],async()=>{});
  const row=name=>findings.find(r=>r.test===name);
  const checks=['Native Tool Calling','流式 Tool Calling','Tool Result 回传','流式 max_tokens 参数','流式 max_completion_tokens 参数','最大输出 Token 参数','JSON Mode','Structured Output'];
  console.log(JSON.stringify({receipts,status:checks.map(name=>row(name)?.status)}));
  if(!process.argv.includes('--baseline')){
    assert.equal(receipts,1);
    for(const name of checks.slice(0,3))assert.equal(row(name).status,'PASS',name);
    for(const name of checks.slice(3,6)){
      assert.equal(row(name).status,'WARNING',name);
      assert.match(row(name).reason,/finish_reason=length/);
    }
    for(const name of checks.slice(6))assert.equal(row(name).status,'PASS',name);
    const body={model:model.alias,messages:[{role:'user',content:'check'}],tools:[{type:'function',function:{name:'gateway_echo',
      parameters:{type:'object',required:['value'],properties:{value:{type:'string'}}}}}],tool_choice:{type:'function',function:{name:'gateway_echo'}}};
    let blocked=0;
    for(scenario of ['length','mixed','schema','duplicate','id','duplicate-key','partial','eof']){
      for(const stream of scenario==='eof'?[true]:[false,true]){
        let leaked=false;
        await assert.rejects(proxy({body:{...body,stream},model,service,metrics:{},signal:AbortSignal.timeout(5000),
          writer:{start(){},async write(event){if(event.includes('"tool_calls"'))leaked=true;}}}),{code:'upstream_protocol_error'});
        assert.equal(leaked,false,scenario);
        blocked++;
      }
    }
    for(scenario of ['mixed','length']){
      const structured={model:model.alias,messages:body.messages,response_format:{type:'json_object'}};
      await assert.rejects(proxy({body:structured,model,service,metrics:{},signal:AbortSignal.timeout(5000),
        writer:{start(){},async write(){}}}),{code:'upstream_protocol_error'});
      blocked++;
    }
    console.log(JSON.stringify({blocked}));
  }
}finally{server.closeAllConnections();server.close();}
