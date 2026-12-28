const test=require('node:test');
const assert=require('node:assert/strict');
const {loginTrace}=require('./login-trace.cjs');
const entry=new URL('https://example.invalid/');
const policy={captchaCheck:'/check',loginPost:'/login',loginSteps:['/prepare']};
function request(path,method='POST'){
 return {url:()=>new URL(path,entry).href,method:()=>method,resourceType:()=> 'xhr'};
}
function status(path,value,code=200){
 const trace=loginTrace(entry,policy);
 trace.track(request(path)).response({status:code,body:Buffer.from(JSON.stringify(value))});
 return trace.reason('');
}
test('only explicit evidence attributes a failure to a code or credentials',()=>{
 assert.equal(status('/check',false),'VERIFICATION_NOT_ACCEPTED');
 assert.equal(status('/check',{message:'验证码已过期'}),'VERIFICATION_EXPIRED');
 assert.equal(status('/login',{msg:'密码错误'}),'ACCOUNT_NOT_ACCEPTED');
 assert.equal(status('/login',{message:'Enter password or captcha'}),'NOT_CONFIRMED');
 assert.equal(status('/prepare',null,401),'NOT_CONFIRMED');
 assert.equal(status('/login',null,403),'LOGIN_HTTP_ERROR');
 assert.equal(status('/login',null,503),'LOGIN_SERVICE_ERROR');
});
test('blocked, network and unrelated failures stay separate, never expose request data',()=>{
 const a=loginTrace(entry,policy);
 a.track(request('/missing')).denied();
 assert.equal(a.reason(''),'LOGIN_POLICY_BLOCKED');
 const b=loginTrace(entry,policy);
 b.track(request('/check?captcha=private','GET')).network();
 assert.equal(b.reason(''),'LOGIN_NETWORK_ERROR');
 const c=loginTrace(entry,policy);
 c.track(request('/telemetry','GET')).denied();
 assert.equal(c.reason(''),'NOT_CONFIRMED');
});
