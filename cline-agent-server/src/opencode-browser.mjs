import {createInterface} from 'node:readline';
import {createConnection} from 'node:net';
import {once} from 'node:events';
import {open,realpath,mkdir,writeFile} from 'node:fs/promises';
import {resolve,posix} from 'node:path';
import {randomUUID,createHash} from 'node:crypto';
import {constants} from 'node:fs';
import {frames} from './oci-shell-wire.mjs';
const tool={name:'test',description:'Offline work/ or output/ HTML; page-relative assets. Fresh browser per call. CSS steps: fill input/select by value (not option click), reload, value checks persistence in same call. press Enter/Space/Escape/ArrowUp/ArrowDown, text contains, exact equals, route checks pathname+query+hash, bars checks SVG rect data-value and heights against JSON number array.',
 inputSchema:{type:'object',required:['path'],additionalProperties:false,properties:{
  path:{type:'string'},assets:{type:'array',items:{type:'string'},maxItems:16},
  viewport:{type:'string',enum:['desktop','tablet','phone']},
  steps:{type:'array',maxItems:40,items:{type:'object',required:['action'],additionalProperties:false,
   properties:{action:{type:'string',enum:['click','fill','press','text','exact','chart','bars','route','reload','value']},selector:{type:'string'},value:{type:'string'}}}}
 }}};

// An MCP section can be larger than a model token count. Keep the independent
// request envelope and file byte limits, and count Unicode code points as JSON Schema does.
const sectionLimit=16*1024;
const chunkTool={name:'chunk',description:'Build long web files in sections. Omit content to resume (hash and tail). Create without hash; append with previous sha256. Stale writes rejected.',
 inputSchema:{type:'object',additionalProperties:false,required:['path'],properties:{
  path:{type:'string'},content:{type:'string',maxLength:sectionLimit},sha256:{type:'string'}}}};

// Pin each directory before descending. Recursive mkdir on an unchecked path
// could follow a workspace symlink before the final file identity check.
async function openSection(path,flags,create){
 const parts=path.split('/');
 const name=parts.pop();
 const directory=constants.O_RDONLY|constants.O_DIRECTORY|constants.O_NOFOLLOW;
 let parent=await open('/workspace',directory);
 try{
  for(const part of parts){
   const child='/proc/self/fd/'+parent.fd+'/'+part;
   if(create){
    try{await mkdir(child,{mode:0o700});}
    catch(error){if(error.code!=='EEXIST')throw error;}
   }
   const next=await open(child,directory);
   await parent.close();
   parent=next;
  }
  return await open('/proc/self/fd/'+parent.fd+'/'+name,flags|constants.O_NOFOLLOW|constants.O_NONBLOCK,0o600);
 }finally{await parent.close();}
}

async function chunk({path,content,sha256}){
 if(typeof path!=='string'||path.length>400||!/^(work|output)\//.test(path)
    ||!/\.(html|js|mjs|css)$/.test(path)
    ||!path.split('/').every(part=>/^[\p{L}\p{N}_-][\p{L}\p{N}_. -]*$/u.test(part)))throw Error('Invalid web section path');
 if(content!==undefined&&(typeof content!=='string'||!content.length||!content.isWellFormed()||[...content].length>sectionLimit))
  throw Error('Invalid web section content');
 const file=resolve('/workspace',path);
 const create=content!==undefined&&sha256===undefined;
 const flags=content===undefined?constants.O_RDONLY:constants.O_RDWR|constants.O_APPEND|(create?constants.O_CREAT|constants.O_EXCL:0);
 const fd=await openSection(path,flags,create);
 try{
  const info=await fd.stat();
  if(!info.isFile()||info.nlink!==1||info.size>2097152||
     await realpath('/proc/self/fd/'+fd.fd)!==file)throw Error('Invalid web file');
  const before=await fd.readFile();
  const hash=createHash('sha256').update(before);
  if(content!==undefined){
   if(!create&&sha256!==hash.copy().digest('hex')){
    // A response can be lost after fsync. Acknowledge exactly that append once.
    const bytes=Buffer.from(content);
    if(before.length>=bytes.length && before.subarray(-bytes.length).equals(bytes) &&
        createHash('sha256').update(before.subarray(0,-bytes.length)).digest('hex')===sha256)
     return {status:'PASSED',path,bytes:before.length,sha256:hash.digest('hex'),alreadyApplied:true};
    throw Error('Stale section; inspect current hash before continuing');
   }
   if(before.length+Buffer.byteLength(content)>2097152)throw Error('Web file exceeds 2 MiB');
   await fd.writeFile(content);
   await fd.sync();
   hash.update(content);
  }
  return {status:'PASSED',path,bytes:before.length+Buffer.byteLength(content??''),sha256:hash.digest('hex'),
   ...(content===undefined?{tail:before.subarray(-480).toString()}: {})};
 }finally{await fd.close();}
}

async function bundle({path,assets=[],steps=[],viewport='desktop'}){
 if(!Array.isArray(assets)||assets.length>16||!Array.isArray(steps)||steps.length>40||typeof path!=='string'||!path.endsWith('.html'))
  throw Error('Expected HTML and bounded interaction steps');
 // Accept both native absolute paths and HTML-relative names without normalizing traversal.
 const relative=name=>{
  if(typeof name!=='string'||name.includes('\\')||name.split('/').includes('..'))throw Error('Invalid project asset');
  return name.replace(/^\/workspace\//,'').replace(/^\.\//,'');
 };
 path=relative(path);
 if(!/^(work|output)\//.test(path))throw Error('Use work/index.html or output/index.html as the preview entry');
 assets=assets.map(name=>{
  const value=relative(name);
  if(value.startsWith('/'))throw Error('Expected a workspace or page-relative asset');
  return /^(work|output)\//.test(value)?value:posix.dirname(path)+'/'+value;
 });
 const files=Object.create(null);
 let remaining=2*1024*1024;
 for(const name of new Set([path,...assets.slice().sort()])){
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
 return {path,steps,viewport,input:JSON.stringify({path,files,steps,viewport}),
  entrySha256:createHash('sha256').update(files[path]).digest('hex'),
  projectSha256:createHash('sha256').update(JSON.stringify(files)).digest('hex')};
}

async function run(args){
 const project=await bundle(args);
 const receipt=await execute(project);
 return receipt.status==='FAILED'?{...receipt,entry:project.path,entrySha256:project.entrySha256}:receipt;
}

async function execute({input,projectSha256}){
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
  return {...receipt,projectSha256};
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
  else if(request.method==='tools/list')result={tools:[tool,chunkTool]};
  else if(request.method==='ping')result={};
  else if(request.method==='tools/call'&&[tool.name,chunkTool.name].includes(request.params.name)&&line.length<=32768){
   const receipt=await (request.params.name===tool.name?run:chunk)(request.params.arguments);
   result={isError:receipt.status!=='PASSED',content:[{type:'text',text:JSON.stringify(receipt)}]};
  }else throw Error('Unsupported request');
  console.log(JSON.stringify({jsonrpc:'2.0',id:request.id,result}));
 }catch(error){
  console.log(JSON.stringify({jsonrpc:'2.0',id:request?.id??null,error:{code:-32602,message:error.code?'Preview unavailable: '+error.code:error.message.slice(0,150)}}));
 }
}
