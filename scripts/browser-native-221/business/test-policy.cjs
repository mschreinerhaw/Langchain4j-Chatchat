const assert=require('node:assert/strict');
const {allow}=require('./policy.cjs');
const {createHash}=require('node:crypto');
const entry=new URL('https://service.invalid/');
const login='mutation Login { login }';
const policy={graphql:'/graphql',query:true,loginHash:createHash('sha256').update(login).digest('hex'),static:['/static/']};
function request(query,path='/graphql',method='POST',kind='fetch'){
 return {url:()=>new URL(path,entry).href,method:()=>method,resourceType:()=>kind,
  headers:()=>({'content-type':'application/json'}),postData:()=>JSON.stringify({query})};
}
for(const body of [login,'mutation Save { save }','query X { x } mutation Save { save }','subscription S { x }','query','']){
 assert.equal(allow(request(body),entry,policy,false),false);
}
assert.equal(allow(request(login),entry,policy,true),true);
assert.equal(allow(request('mutation Save { save }'),entry,policy,true),false);
assert.equal(allow(request('query X { x }'),entry,policy,false),true);
for(const path of ['https://another.invalid/static/app.js','/static/%2Fdelete','/delete','/graphql?method=delete']){
 assert.equal(allow(request(null,path,'GET','script'),entry,policy,false),false);
}
console.log('PASS query, login binding, mutation, mixed operations, invalid body, origin and path checks');
