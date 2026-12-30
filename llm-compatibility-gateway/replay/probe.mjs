// Run with stdin in the authorized gateway container. Persist stdout privately on the host.
import {DatabaseSync} from 'node:sqlite';
import {unseal} from '/app/dist/server/credentials.js';
import https from 'node:https';
const db = new DatabaseSync('/app/data/gateway.sqlite',{readOnly:true});
const {models,services} = JSON.parse(db.prepare('select payload from revisions order by version desc limit 1').get().payload);
db.close();
const model=models.find(m=>m.enabled && m.alias==='Qwen3.8-27B');
const s=services.find(service=>service.enabled && service.id===model.service);
const url=new URL(s.chatPath,s.origin);
if(url.protocol!=='https:' || url.origin!==s.origin) throw Error('origin mismatch');
const body={model:model.upstream,stream:true,return_token_ids:true,enable_thinking:false,max_tokens:256,
  messages:[{role:'user',content:'Call lookup once with city set to Shanghai.'}],
  tools:[{type:'function',function:{name:'lookup',description:'Look up a city',parameters:{type:'object',properties:{city:{type:'string'}},required:['city']}}}],
  tool_choice:'auto'};
const key=unseal(s.apiKey,Buffer.from(process.env.CONFIG_ENCRYPTION_KEY,'hex'));
if(process.argv[2]==='send'){
  const req=https.request(url,{method:'POST',agent:false,headers:{'content-type':'application/json',[s.authHeader]:s.authPrefix+key},
    signal:AbortSignal.timeout(90000)},res=>{
    console.log(JSON.stringify({request:body,status:res.statusCode}));
    res.pipe(process.stdout);
  });
  req.end(JSON.stringify(body));
}else console.log('preflight',model.alias,Boolean(key));
