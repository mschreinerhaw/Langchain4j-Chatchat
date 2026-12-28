// Run in the Playwright worker with --network none. No business server is contacted.
const assert=require('node:assert/strict');
const {start}=require('./browser.cjs');
const url='http://fixture.invalid/';
process.env.BROWSER_ORIGIN=new URL(url).origin;
process.env.BROWSER_HTTP_ENTRY=url;
const mockPath=require.resolve('./fetch.cjs');
require(mockPath);
let calls=0;
require.cache[mockPath].exports=async q=>{
 const path=new URL(q.url()).pathname;
 const html='<main>Test</main><script>fetch("/items",{method:"POST"}).catch(()=>{});</script>';
 if(path==='/items')calls++;
 return {status:200,body:Buffer.from(path==='/'?html:'{}'),headers:{'content-type':path==='/'?'text/html':'application/json'}};
};
(async()=>{
 for(const allowed of [false,true]){
  const session=await start({url,loginMode:'NONE',policy:JSON.stringify({password:'input[type=password]',readPost:allowed?['/items']:[]})},false);
  try{
   await session.run({action:'open',credentials:{}});
   const snap=await session.run({action:'snapshot',credentials:{}});
   assert.equal(snap.status,'OK');
   assert.equal(snap.pageIssue,allowed?undefined:'PAGE_POLICY_BLOCKED');
   assert.equal(calls,allowed?1:0);
   if(!allowed)assert.equal(snap.recentRequestFailures[0].method,'POST');
  }finally{await session.close();}
 }
 console.log('PASS blocked and allowed page requests');
})().catch(e=>{console.error(e);process.exitCode=1;});