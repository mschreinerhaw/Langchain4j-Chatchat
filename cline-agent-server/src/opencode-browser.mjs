import {createInterface} from 'node:readline';
import {createConnection} from 'node:net';
import {once} from 'node:events';
import {open,realpath,mkdir,writeFile} from 'node:fs/promises';
import {resolve} from 'node:path';
import {randomUUID,createHash} from 'node:crypto';
import {constants} from 'node:fs';
import {frames} from './oci-shell-wire.mjs';

const tool={name:'test',description:'Test work/ or output/ HTML in offline Chromium. Include relative workspace assets. Steps use CSS selectors; text asserts visible substring. Returns errors and screenshot path.',
 inputSchema:{type:'object',required:['path'],additionalProperties:false,properties:{
  path:{type:'string'},assets:{type:'array',items:{type:'string'},maxItems:16},
  steps:{type:'array',maxItems:20,items:{type:'object',required:['action','selector'],additionalProperties:false,
   properties:{action:{type:'string',enum:['click','fill','text']},selector:{type:'string'},value:{type:'string'}}}}
 }}};

async function bundle({path,assets=[],steps=[]}){
 if(!Array.isArray(assets)||assets.length>16||!Array.isArray(steps)||steps.length>20||!path?.endsWith('.html'))
  throw Error('Expected HTML and bounded interaction steps');
 const files=Object.create(null);
 let remaining=2*1024*1024;
 for(const name of [path,...assets]){
  if(typeof name!=='string'||name.length>400||!/^(work|output)\//.test(name)||!/\.(html|js|mjs|css|json|svg)$/.test(name)
     ||!name.split('/').every(p=>/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]*$/u.test(p)))throw Error('Invalid preview path');
  const file=resolve('/workspace',name);
  const handle=await open(file,constants.O_RDONLY|constants.O_NOFOLLOW|constants.O_NONBLOCK);
  try{
   const stat=await handle.stat();
   if(!stat.isFile()||stat.nlink!==1||await realpath('/proc/self/fd/'+handle.fd)!==file||stat.size>remaining)
    throw Error('Expected local regular files up to 2 MiB');
   const data=Buffer.alloc(stat.size);
   if((await handle.read(data)).bytesRead!==data.length)throw Error('Preview source changed');
   files[name]=data.toString('utf8');
   remaining-=stat.size;
  }finally{await handle.close();}
 }
 return JSON.stringify({path,files,steps});
}

async function run(args){
 const input=await bundle(args);
 const socket=createConnection({path:'/run/runtime-os/oci-shell/execution.sock',allowHalfOpen:true});
 const timer=setTimeout(()=>socket.destroy(Error('Browser timeout')),42000);
 socket.on('error',()=>{});
 try{
  await once(socket,'connect');
  socket.end(JSON.stringify({argv:['--runtime-browser-v1'],environment:{},cwd:'/workspace'})+'\n'+input);
  const chunks=[];
  let size=0,exit;
  for await(const {channel,bytes} of frames(socket)){
   if(channel===3)exit=bytes[0];
   if(channel!==1)continue;
   size+=bytes.length;
   if(size>6*1024*1024)throw Error('Oversize preview');
   chunks.push(bytes);
  }
  if(exit!==0)throw Error('Browser execution unavailable');
  const {data,...receipt}=JSON.parse(Buffer.concat(chunks).toString());
  if(data){
   const png=Buffer.from(data,'base64');
   if(png.toString('hex',0,8)!=='89504e470d0a1a0a')throw Error('Invalid screenshot');
   const name='work/preview-'+randomUUID()+'.png';
   await mkdir('/workspace/work',{recursive:true});
   if(await realpath('/workspace/work')!=='/workspace/work')throw Error('Invalid workspace');
   await writeFile('/workspace/'+name,png,{flag:'wx',mode:0o600});
   receipt.screenshot=name;
   receipt.sha256=createHash('sha256').update(png).digest('hex');
  }
  return receipt;
 }finally{clearTimeout(timer);socket.destroy();}
}

if(process.getuid()!==10001)throw Error('Restricted Worker required');
for await(const line of createInterface({input:process.stdin})){
 let request;
 try{
  request=JSON.parse(line);
  if(request.id===undefined)continue;
  let result;
  if(request.method==='initialize')result={protocolVersion:'2025-03-26',capabilities:{tools:{}},serverInfo:{name:'runtime-browser',version:'1.0.0'}};
  else if(request.method==='tools/list')result={tools:[tool]};
  else if(request.method==='ping')result={};
  else if(request.method==='tools/call'&&request.params.name===tool.name&&line.length<=32768){
   const receipt=await run(request.params.arguments);
   result={isError:receipt.status!=='PASSED',content:[{type:'text',text:JSON.stringify(receipt)}]};
  }else throw Error('Unsupported request');
  console.log(JSON.stringify({jsonrpc:'2.0',id:request.id,result}));
 }catch(error){
  console.log(JSON.stringify({jsonrpc:'2.0',id:request?.id??null,error:{code:-32602,message:error.code?'Preview unavailable: '+error.code:error.message.slice(0,150)}}));
 }
}
