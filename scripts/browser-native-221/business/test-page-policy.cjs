// Run in the Playwright worker with --network none. No business server is contacted.
const assert=require('node:assert/strict');
const {start}=require('./browser.cjs');
const url='http://fixture.invalid/';
process.env.BROWSER_ORIGIN=new URL(url).origin;
process.env.BROWSER_HTTP_ENTRY=url;
const mockPath=require.resolve('./fetch.cjs');
require(mockPath);
let calls=0,saves=0;
require.cache[mockPath].exports=async q=>{
 const path=new URL(q.url()).pathname;
 const html='<main>Test</main><button onclick="fetch(\'/save\',{method:\'PATCH\'}).catch(()=>{})">Save</button><table><tr><th>Code</th></tr><tr><td>0001</td></tr><tr hidden><td>hidden</td></tr></table><script>fetch("/items",{method:"POST"}).catch(()=>{});</script>';
 if(path==='/items')calls++;
 if(path==='/save')saves++;
 return {status:200,body:Buffer.from(path==='/'?html:'{}'),headers:{'content-type':path==='/'?'text/html':'application/json'}};
};
(async()=>{
 for(const allowed of [false,true]){
  const session=await start({url,loginMode:'NONE',policy:JSON.stringify({allowXlsxExport:allowed,password:'input[type=password]',readPost:allowed?['/items']:[]})},false);
  try{
   await session.run({action:'open',credentials:{}});
   const snap=await session.run({action:'snapshot',credentials:{}});
   assert.equal(snap.status,'OK');
   if(allowed){
    const input={id:snap.visibleTables[0].id};
    const r=await session.run({action:'download',input,credentials:{},workbook:true});
    assert.deepEqual(r.table.rows,[['0001']]);
    assert.equal((await session.run({action:'download',input,credentials:{}})).status,'DENIED');
   }else assert.equal(snap.visibleTables,undefined);
   assert.equal(snap.pageIssue,allowed?undefined:'PAGE_POLICY_BLOCKED');
   assert.equal(calls,allowed?1:0);
   if(!allowed)assert.equal(snap.recentRequestFailures[0].method,'POST');
  }finally{await session.close();}
 }
 for(const operationMode of ['READ_ONLY','EDIT']){
  const session=await start({url,loginMode:'NONE',operationMode,editRoutes:'PATCH /save',
   policy:JSON.stringify({password:'input[type=password]'})},false);
  try{
   await session.run({action:'open',credentials:{}});
   const snap=await session.run({action:'snapshot',credentials:{}});
   const ref=snap.snapshot.match(/button "Save".*?ref=(e\d+)/)[1];
   await session.run({action:'click',input:{ref},credentials:{}});
   assert.equal(saves,operationMode==='EDIT'?1:0);
  }finally{await session.close();}
 }
 console.log('PASS blocked and allowed page requests');
})().catch(e=>{console.error(e);process.exitCode=1;});