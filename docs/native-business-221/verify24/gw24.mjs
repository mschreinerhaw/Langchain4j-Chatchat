import http from 'node:http';
import fs from 'node:fs';
import {proxy} from './dist/server/proxy.js';
const alias='qwen3.8-27b'
const upstream=http.createServer((req,res)=>{ const r=http.request({socketPath:'/io/up',path:'/v1/chat/completions',method:'POST',headers:{'content-type':'application/json'}},u=>{res.writeHead(u.statusCode,{'content-type':u.headers['content-type']});u.pipe(res)}); r.on('error',e=>{res.writeHead(502);res.end()});req.pipe(r) })
await new Promise(ok=>upstream.listen(18092,'127.0.0.1',ok))
const model={alias,upstream:alias,enabled:true,service:'lab',processingMode:'CUSTOM',rules:[],profileRules:{},capabilities:{},sseEnd:'strict',requestParameters:[],requestTimeoutMinutes:5,protocol:{tools:'qwen25',allowToolText:true}}
const service={id:'lab',name:'lab',enabled:true,framework:'openai',origin:'http://127.0.0.1:18092',chatPath:'/v1/chat/completions',modelsPath:'/v1/models',connectMs:8000,firstMs:120000,idleMs:120000,concurrency:2,authHeader:'authorization',authPrefix:'Bearer '}
const gw=http.createServer(async(req,res)=>{
try{let raw='';for await(const chunk of req) raw+=chunk.toString('binary')
const body=JSON.parse(Buffer.from(raw,'binary').toString())
if(body.model!==alias || req.url!='/v1/chat/completions')throw Error('scope')
const out=await proxy({model,service,body,signal:AbortSignal.timeout(260000),metrics:{},writer:{start:status=>res.writeHead(status,{'content-type':'text/event-stream'}),write:async s=>{res.write(s)}}})
if(out.data!==undefined){res.writeHead(out.status,{'content-type':'application/json'});res.end(JSON.stringify(out.data))}else res.end()
}catch(e){console.error(String(e).slice(0,130));if(!res.headersSent)res.writeHead(502);res.end()}})
gw.listen('/io/gw',()=>fs.chmodSync('/io/gw',0o666))
