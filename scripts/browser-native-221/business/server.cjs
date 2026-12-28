const net=require('node:net'),fs=require('node:fs');
const {start}=require('./browser.cjs');
const sessions=new Map(),busy=new Set();
const {createLoginCache}=require('./login-cache.cjs');
const logins=createLoginCache(Number(process.env.BROWSER_LOGIN_TTL_SECONDS||0));
const file=process.env.BROWSER_LEASE?'/tmp/session.sock':'/run/biz/browser.sock';
async function close(key){
 const s=sessions.get(key);
 if(s){sessions.delete(key);await s.close().catch(()=>{});}
}
setInterval(()=>{
 for(const [key,s] of sessions)if(!busy.has(key)&&Date.now()-s.time>180000)close(key);
},10000);
async function handle(r){
 const key=JSON.stringify([r.owner,r.template,r.loginScope]);
 if(busy.has(key))return {status:'BUSY'};
 busy.add(key);
 try{
  const version=JSON.stringify([r.revision,r.asset.id,r.asset.revision,r.asset.operationMode,r.nativeTests===true]);
  let s=sessions.get(key);
  if(r.action==='close'){await close(key);return {status:'CLOSED'};}
  if(r.action==='open'){
   await close(key);
   if(sessions.size+busy.size>4)return {status:'BUSY'};
   const saved=logins.forRequest(r);
   s=await start(r.asset,r.nativeTests===true,saved?.get());
   s.saved=saved;
   s.version=version;sessions.set(key,s);
  }
  if(!s||version!==s.version){await close(key);return {status:'OPEN_REQUIRED'};}
  s.time=Date.now();
  let timer,timedOut=false;
  try{
   const run=async()=>{
    let value=await s.run(r);
    if(r.action==='open'&&value.status==='RESTORE_UNCONFIRMED'&&s.saved){
     // Discard stale cookies and start clean once. No login submission or credential retry.
     const saved=s.saved;
     saved.clear();
     await close(key);
     s=await start(r.asset,r.nativeTests===true);
     if(timedOut){await s.close();throw Error('Timeout');}
     s.saved=saved;s.version=version;s.time=Date.now();
     sessions.set(key,s);
     value=await s.run(r);
     value.sessionRecovery='FRESH_CONTEXT';
    }
    return value;
   };
   const result=await Promise.race([run(),new Promise((_,reject)=>{timer=setTimeout(()=>{
    timedOut=true;reject(Error('Timeout'));
   },39000);})]);
   if(s.saved){
    if(r.action==='login'&&result.status==='AUTHENTICATED'||r.action==='open'&&result.loginInfo?.sso==='CONFIRMED'){
     const state=await s.loginState().catch(()=>null);
     if(state)s.saved.put(state);
    }else if(['OPEN_REQUIRED','LOGIN_REQUIRED','LOGIN_FAILED','HUMAN_REQUIRED'].includes(result.status))s.saved.clear();
   }
   return result;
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
