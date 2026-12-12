import {createServer} from 'node:http';
import {Readable} from 'node:stream';
import {pipeline} from 'node:stream/promises';
import {fileURLToPath} from 'node:url';

const pathPattern=/^\/api\/v1\/coding\/tasks\/runs\/([A-Za-z0-9_-]{1,128})\/([A-Za-z0-9_-]{1,128})\/delivery\/([A-Za-z0-9_-]{1,128})\/content$/;
const artifactKinds=new Set(['CODE','ARTIFACT']);

export function rollbackDownloads(origin,{fetcher=fetch}={}) {
 const upstream=new URL(origin);
 if(!['http:','https:'].includes(upstream.protocol)||upstream.href!==upstream.origin+'/'
    ||upstream.username||upstream.password)throw new TypeError('Fixed legacy Java origin required');

 function reply(res,status){
  res.writeHead(status,{'cache-control':'no-store','content-type':'application/json'});
  res.end(JSON.stringify({message:status===401?'Authentication required':'Artifact download unavailable'}));
 }
 return createServer(async(req,res)=>{
  const match=pathPattern.exec(req.url??'');
  if(!match)return reply(res,404);
  if(req.method!=='GET')return reply(res,405);
  const auth=req.headers.authorization;
  if(typeof auth!=='string'||!/^Bearer [^\s]+$/.test(auth)||auth.length>16384)return reply(res,401);
  const [,run,task,id]=match;
  const path='/api/v1/coding-monitor/tasks/'+run+'/'+task+'/artifacts';
  const controller=new AbortController();
  res.once('close',()=>controller.abort());
  const headers={authorization:auth};
  try{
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
 rollbackDownloads(process.env.RUNTIME_ROLLBACK_JAVA_ORIGIN).listen(
  Number(process.env.RUNTIME_ROLLBACK_PORT??8080),process.env.RUNTIME_ROLLBACK_BIND??'127.0.0.1');
}
