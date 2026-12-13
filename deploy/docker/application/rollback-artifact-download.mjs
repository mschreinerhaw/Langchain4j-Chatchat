import {createServer} from 'node:http';
import {Readable} from 'node:stream';
import {pipeline} from 'node:stream/promises';
import {fileURLToPath} from 'node:url';

const pathPattern=/^\/api\/v1\/coding\/tasks\/runs\/([A-Za-z0-9_-]{1,128})\/([A-Za-z0-9_-]{1,128})\/delivery\/([A-Za-z0-9_-]{1,128})\/content$/;
const eventPathPattern=/^\/api\/v1\/coding-monitor\/tasks\/[A-Za-z0-9_-]{1,256}\/[A-Za-z0-9_-]{1,128}\/events$/;
const artifactKinds=new Set(['CODE','ARTIFACT']);

function fixedOrigin(origin) {
 const upstream=new URL(origin);
 if(!['http:','https:'].includes(upstream.protocol)||upstream.href!==upstream.origin+'/'
    ||upstream.username||upstream.password)throw new TypeError('Fixed Java origin required');
 return upstream;
}

export function rollbackDownloads(origin,{fetcher=fetch,eventHistoryOrigin}={}) {
 const upstream=fixedOrigin(origin);
 const events=eventHistoryOrigin?fixedOrigin(eventHistoryOrigin):null;

 function reply(res,status){
  res.writeHead(status,{'cache-control':'no-store','content-type':'application/json'});
  res.end(JSON.stringify({message:status===401?'Authentication required':'Artifact download unavailable'}));
 }
 return createServer(async(req,res)=>{
  const request=req.url??'';
  const match=pathPattern.exec(request);
  const pathname=request.split('?',1)[0];
  const history=events&&eventPathPattern.test(pathname);
  if(!match&&!history)return reply(res,404);
  if(req.method!=='GET')return reply(res,405);
  const auth=req.headers.authorization;
  if(typeof auth!=='string'||!/^Bearer [^\s]+$/.test(auth)||auth.length>16384)return reply(res,401);
  const controller=new AbortController();
  res.once('close',()=>controller.abort());
  const headers={authorization:auth};
  try{
   if(history){
    if(request.length>576)return reply(res,400);
    const input=new URL(request,events);
    const params=new URLSearchParams();
    for(const [key,value] of input.searchParams){
     if(!['afterSequence','beforeSequence','limit'].includes(key)||params.has(key)||!/^\d{1,19}$/.test(value))
      return reply(res,400);
     params.set(key,value);
    }
    const read=new URL(pathname,events);
    read.search=params.toString();
    const result=await fetcher(read,{headers:{...headers,accept:'application/json'},redirect:'error',
     signal:AbortSignal.any([controller.signal,AbortSignal.timeout(30000)])});
    if(!result.ok||!result.body){
     await result.body?.cancel();
     return reply(res,[400,401,403,404].includes(result.status)?result.status:502);
    }
    res.writeHead(200,{'cache-control':'no-store','x-content-type-options':'nosniff','content-type':'application/json'});
    await pipeline(Readable.fromWeb(result.body),res,{signal:controller.signal});
    return;
   }
   const [,run,task,id]=match;
   const path='/api/v1/coding-monitor/tasks/'+run+'/'+task+'/artifacts';
   const list=await fetcher(new URL(path,upstream),{
    headers:{...headers,accept:'application/json'},redirect:'error',
    signal:AbortSignal.any([controller.signal,AbortSignal.timeout(15000)])});
   if(!list.ok){await list.body?.cancel();return reply(res,[401,403,404].includes(list.status)?list.status:502);}
   // The legacy monitor applies its task/user/run scope on every read.
   let total=0;const chunks=[];
   for await(const chunk of list.body??[]){
    total+=chunk.length;if(total>2*1024*1024)throw Error('Artifact metadata exceeds compatibility limit');
    chunks.push(chunk);
   }
   const files=JSON.parse(Buffer.concat(chunks,total).toString('utf8')).data?.files;
   if(!Array.isArray(files))return reply(res,502);
   const item=files.find(f=>f.id===id&&f.runId===run&&f.taskId===task&&f.state==='AVAILABLE'
    &&artifactKinds.has(f.kind)&&typeof f.sourceRef==='string'
    &&/^coding-node(?:-partial)?:/.test(f.sourceRef));
   if(!item||!Number.isSafeInteger(item.size)||item.size<0)return reply(res,404);
   const content=await fetcher(new URL(path+'/'+id+'/content?download=true',upstream),
    {headers,redirect:'error',signal:controller.signal});
   if(!content.ok){await content.body?.cancel();return reply(res,[401,403,404].includes(content.status)?content.status:502);}
   if(!content.body||content.headers.get('content-length')!==String(item.size)){
    await content.body?.cancel();return reply(res,502);
   }
   const disposition=content.headers.get('content-disposition');
   res.writeHead(200,{'cache-control':'no-store','x-content-type-options':'nosniff',
    'content-type':'application/octet-stream','content-length':String(item.size),
    'content-disposition':disposition?.startsWith('attachment;')?disposition:'attachment'});
   await pipeline(Readable.fromWeb(content.body),res,{signal:controller.signal});
  }catch{
   if(!res.headersSent&&!res.destroyed)reply(res,502);
   else if(!res.writableEnded)res.destroy();
  }
 });
}

if(process.argv[1]===fileURLToPath(import.meta.url)){
 rollbackDownloads(process.env.RUNTIME_ROLLBACK_JAVA_ORIGIN,{
  eventHistoryOrigin:process.env.RUNTIME_ROLLBACK_EVENT_HISTORY_ORIGIN
 }).listen(
  Number(process.env.RUNTIME_ROLLBACK_PORT??8080),process.env.RUNTIME_ROLLBACK_BIND??'127.0.0.1');
}
