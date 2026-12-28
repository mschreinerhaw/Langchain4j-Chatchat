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
const forms={loginSteps:['/session'],readPost:['/preferences/read'],timedRead:['/image'],captchaCheck:'/check'};
const check=request(null,'/check?captcha=Ab12','GET');
assert.equal(allow(check,entry,forms,true,'Ab12'),true);
assert.equal(allow(check,entry,forms,false,'Ab12'),false);
assert.equal(allow(check,entry,forms,true,'other'),false);
assert.equal(allow(request(null,'/check?captcha=Ab12&save=1','GET'),entry,forms,true,'Ab12'),false);
assert.equal(allow(request(null,'/session'),entry,forms,false),false);
assert.equal(allow(request(null,'/session'),entry,forms,true),true);
assert.equal(allow(request(null,'/preferences/read'),entry,forms,false),true);
assert.equal(allow(request(null,'/preferences/read?write=1'),entry,forms,false),false);
for(const path of ['/image?t=1234567890123','/image?_t=0.34567'])
 assert.equal(allow(request(null,path,'GET'),entry,forms,false),true);
for(const path of ['/image?t=1','/image?t=1234567890123&x=1','/image?_t=0.2&save=true'])
 assert.equal(allow(request(null,path,'GET'),entry,forms,false),false);
console.log('PASS query, login binding, mutation, mixed operations, invalid body, origin and path checks');

const edits=new Set(['PATCH /items','POST /items','POST /graphql']);
for(const [url,method,authorized] of [['/items','PATCH',true],['/items','POST',true],
 ['/items','PUT',false],['/items','DELETE',false],['/items?a=b','POST',false],
 ['/items/other','POST',false],['https://other.invalid/items','PATCH',false],['/graphql','POST',false]]){
 const req=request('mutation Save { save }',url,method);
 assert.equal(allow(req,entry,policy,false),false);
 assert.equal(allow(req,entry,policy,true,undefined,edits),false);
 assert.equal(allow(req,entry,policy,false,undefined,edits),authorized);
}
