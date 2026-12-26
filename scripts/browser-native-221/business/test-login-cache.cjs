const assert=require('node:assert/strict');
const {createLoginCache}=require('./login-cache.cjs');
let t=0;
const req={loginScope:['tenant','user','workspace','client'],template:'tpl',revision:1,
 asset:{id:'id',url:'https://example.invalid/',revision:1,loginMode:'PASSWORD'}};
const cache=createLoginCache(900,()=>t);
const state={cookies:[{}],origins:[]};
assert.equal(createLoginCache(0).forRequest(req),null);
assert.equal(cache.forRequest({...req,loginScope:null}),null);
assert.equal(cache.forRequest({...req,nativeTests:true}),null);
cache.forRequest(req).put(state);
for(const key of [0,1,2,3]){
 const loginScope=[...req.loginScope];loginScope[key]='other';
 assert.equal(cache.forRequest({...req,loginScope}).get(),undefined);
}
for(const patch of [{revision:2},{asset:{...req.asset,revision:2}},{template:'other'}])
 assert.equal(cache.forRequest({...req,...patch}).get(),undefined);
assert.equal(cache.forRequest({...req,owner:'next task'}).get(),state);
t=600000;
assert.equal(cache.forRequest(req).get(),undefined);
cache.forRequest(req).put(state);
cache.forRequest(req).clear();
assert.equal(cache.forRequest(req).get(),undefined);
console.log('PASS disabled, identity, revision, template, expiration and logout');
