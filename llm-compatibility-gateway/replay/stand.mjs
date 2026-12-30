// Optional upstream for an isolated, internal-only demonstration container.
// It only understands the single diagnostic schema. Never load this in production.
import {createServer} from 'node:http';
import {once} from 'node:events';
import {wire} from './fixtures.mjs';
import {render} from './business.mjs';
import assert from 'node:assert/strict';
if(process.env.FIELD_DEMO!=='isolated')throw Error('Demo disabled');
const origin='http://127.0.0.1:18182';
const models=['qwen','deepseek','glm','unconfigured','truncated','invalid','unknown'];
if(import.meta.main){
  const headers={'content-type':'application/json'};
  async function admin(path,body,method='POST'){
    const res=await fetch('http://127.0.0.1:18081/admin/'+path,{method,headers,body:JSON.stringify(body)});
    assert.equal(res.status,200,path);
    if(path==='login')headers.cookie=res.headers.get('set-cookie').split(';')[0];
    return res.json();
  }
  await admin('login',{password:process.env.ADMIN_PASSWORD});
  if(process.argv[2]==='init'){
    const config={services:[{id:'simulation',name:'Loopback simulation',origin}],
      models:models.map(name=>({alias:'demo-'+name,service:'simulation',upstream:name,
        protocol:{tools:['glm','deepseek'].includes(name)?name:name==='unconfigured'?'openai':'qwen'}}))};
    await admin('config',{version:1,config},'PUT');
  }
  const {version,config}=await admin('config',undefined,'GET');
  assert.equal(config.services.length,1);
  assert.equal(config.services[0].origin,origin);
  assert.equal(version,2);
  const results=[];
  for(const name of models){
    const alias='demo-'+name;
    const p=await admin('protocol-probe',{version,alias});
    results.push({alias,detected:p.detected,current:p.current,suggestion:p.suggested?.tools});
    assert.equal(p.current,['qwen','deepseek','glm'].includes(name),alias);
    if(name==='unconfigured')assert.equal(p.suggested?.tools,'qwen');
    if(name==='truncated')await admin('request-capture',{alias});
    const response=await fetch('http://127.0.0.1:18080/v1/chat/completions',{
      method:'POST',headers:{'content-type':'application/json',authorization:'Bearer '+process.env.GATEWAY_API_KEY,
        'x-runtime-session-id':'stand-session','x-runtime-task-id':'stand-task',
        'x-runtime-request-id':'stand-request-'+name,'x-runtime-attempt-id':'stand-attempt-'+name},
      body:JSON.stringify({model:alias,stream:true,messages:[{role:'user',content:'Demo'}],
        tools:[{type:'function',function:{name:'gateway_echo',parameters:{type:'object',
          properties:{value:{type:'string'}},required:['value'],additionalProperties:false}}}]})});
    await response.text();
    if(name==='truncated'){
      const f=await admin('request-capture/export',undefined,'GET');
      assert.equal(f.expected,'rejected');
      assert.doesNotMatch(JSON.stringify(f),/gateway_echo|value|Demo/);
      await admin('request-capture',{},'DELETE');
    }
  }
  const {protocol}=await admin('overview',undefined,'GET');
  for(const [model,key] of [['truncated','truncated'],['invalid','invalid'],['unconfigured','leaked'],['unknown','unknown']])
    assert.ok(protocol.find(r=>r.model==='demo-'+model)?.[key]>0,key);
  console.log(JSON.stringify({results,protocol}));
}else{
  const server=createServer(async(req,res)=>{
    try{
      let body='';
      for await(const chunk of req){
        body+=chunk;
        if(body.length>(process.env.ROLLING_BENCH==='disposable'?600000:32000))throw Error();
      }
      const {model,tools,stream}=JSON.parse(body);
      if(!models.includes(model)||!stream||tools?.length!==1||tools[0].function.name!=='gateway_echo')throw Error();
      const args=model==='invalid'?{wrong:'OK'}:{value:'OK'};
      let raw=render(model==='deepseek'?'deepseek':'qwen',[['gateway_echo',args]]);
      if(model==='glm')raw='<tool_call>gateway_echo<arg_key>value</arg_key><arg_value>OK</arg_value></tool_call>';
      if(model==='unknown')raw='<tool_call_future>';
      if(model==='truncated')raw=raw.slice(0,-5);
      res.writeHead(200,{'content-type':'text/event-stream'});
      res.end(wire({raw},13));
    }catch{res.writeHead(400);res.end();}
  });
  server.listen(18182,'127.0.0.1');
  await once(server,'listening');
  server.unref();
}
