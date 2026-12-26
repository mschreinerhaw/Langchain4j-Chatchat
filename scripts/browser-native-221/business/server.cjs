const net=require('node:net'),fs=require('node:fs');
const {start}=require('./browser.cjs');
const sessions=new Map(),busy=new Set();
const file='/run/biz/browser.sock';
async function close(key){
 const s=sessions.get(key);
 if(s){sessions.delete(key);await s.close().catch(()=>{});}
}
setInterval(()=>{
 for(const [key,s] of sessions)if(!busy.has(key)&&Date.now()-s.time>180000)close(key);
},10000);
async function handle(r){
 const key=JSON.stringify([r.owner,r.template]);
 if(busy.has(key))return {status:'BUSY'};
 busy.add(key);
 try{
  const version=JSON.stringify([r.revision,r.asset.id,r.asset.revision,r.nativeTests===true]);
  let s=sessions.get(key);
  if(r.action==='close'){await close(key);return {status:'CLOSED'};}
  if(r.action==='open'){
   await close(key);
   if(sessions.size+busy.size>4)return {status:'BUSY'};
   s=await start(r.asset,r.nativeTests===true);
   s.version=version;sessions.set(key,s);
  }
  if(!s||version!==s.version){await close(key);return {status:'OPEN_REQUIRED'};}
  s.time=Date.now();
  let timer;
  try{
   return await Promise.race([s.run(r),new Promise((_,reject)=>{timer=setTimeout(()=>reject(Error('Timeout')),39000);})]);
  }catch(e){
   if(e.message==='Timeout')await close(key);
   return {status:'ACTION_FAILED'};
  }finally{clearTimeout(timer);}
 }finally{busy.delete(key);}
}
fs.rmSync(file,{force:true});
net.createServer(c=>{
 c.on('error',()=>{});c.setTimeout(48000,()=>c.destroy());
 let raw='';
 c.setEncoding('utf8');
 c.on('data',buf=>{
  raw+=buf;
  if(raw.length>120000)return c.destroy();
  if(!raw.includes('\n'))return;
  c.pause();
  Promise.resolve().then(()=>handle(JSON.parse(raw))).then(r=>c.end(JSON.stringify(r)),()=>c.end('{"status":"UNAVAILABLE"}'));
 });
}).listen(file,()=>fs.chmodSync(file,0o600));
