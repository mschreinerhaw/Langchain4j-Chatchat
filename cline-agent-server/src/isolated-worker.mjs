// The Agent has no network interface except loopback. Only its own broker socket
// is mounted. This proxy transports bytes; all native model/tool decisions remain in Cline.
import {captureRequest,monitorReply} from './parameter-gateway.mjs';
import http from 'node:http';
import {observeResource} from './opencode-analysis/resource-receipts.mjs';
import {readFileSync} from 'node:fs';
import {permitsNativeBrokerRequest} from './task-contract.mjs';
import {acceptsOpenCodeLocalAuthorization} from './opencode-local-auth.mjs';
const config=JSON.parse(readFileSync(process.env.CLINE_SERVER_CONFIG,'utf8'));
const proxy=http.createServer((req,res)=>{
 if(!permitsNativeBrokerRequest(config,req.method,req.url)){res.writeHead(403);res.end();return;}
 if(config.engineType==='OPENCODE'&&!acceptsOpenCodeLocalAuthorization(req.headers.authorization)){
  res.writeHead(401);res.end();return;
 }
 const headers={...req.headers,host:'broker.local'};
 const channel=headers['x-runtime-resource-channel'];
 delete headers['x-runtime-resource-channel'];
 if(config.engineType==='OPENCODE')headers.authorization='Bearer '+config.apiKey;
 const key=headers['x-runtime-parameter-channel'];
 delete headers['x-runtime-parameter-channel'];
 function forward(ctx,length){
 if(length!==undefined){delete headers['transfer-encoding'];headers['content-length']=String(length);}
 const upstream=http.request({socketPath:'/run/runtime-os/coding-node/bridge/broker.sock',path:req.url,method:req.method,headers},reply=>{
  if(reply.runtimeRejection){
   reply.resume();
   res.writeHead(200,{'content-type':'application/json','cache-control':'no-store'});
   res.end(reply.runtimeRejection);
   return;
  }
  monitorReply(ctx,reply);
  res.writeHead(reply.statusCode,reply.headers);reply.pipe(res);reply.on('error',()=>res.destroy());
 });upstream.on('error',()=>{if(!res.headersSent)res.writeHead(503);res.end();});
 if(channel&&req.url==='/mcp')observeResource(channel,req,upstream);
 res.on('close',()=>upstream.destroy());
 return upstream;
 }
 if(!captureRequest(req,key,forward))req.pipe(forward());
});
await new Promise((resolve,reject)=>{proxy.once('error',reject);proxy.listen(18329,'127.0.0.1',resolve);});
await import('./server.mjs');
