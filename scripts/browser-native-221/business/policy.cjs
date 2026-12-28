const {parse}=require('graphql');
const {createHash}=require('node:crypto');

// Only administrator-reviewed origins, static paths and query transports.
// The data owner must review GET semantics and GraphQL resolver side effects.
function allow(q,entry,policy,auth,verification,edits){
 const u=new URL(q.url());
 if(u.origin!==entry.origin||u.username||u.password||u.pathname.includes('%'))return false;
 const path=u.pathname,method=q.method(),kind=q.resourceType();
 if(method==='GET'){
  if(path===entry.pathname&&kind==='document'&&!u.search)return true;
  if(auth&&path===policy.captchaCheck&&['xhr','fetch'].includes(kind)&&typeof verification==='string'
     &&/^[A-Za-z0-9]{1,12}$/.test(verification)&&u.search==='?captcha='+verification)return true;
  if(['script','stylesheet','image','font','worker'].includes(kind)&&
     policy.static?.some(s=>s.startsWith('/')&&s.endsWith('/')&&s.length>1&&path.startsWith(s)))return true;
  if(Array.isArray(policy.timedRead)&&policy.timedRead.includes(path)&&/^\?(?:(?:t|_|_t|timestamp)=\d{10,13}|_t=0\.\d{1,20})$/.test(u.search))return true;
  return policy.read?.includes(path+u.search)===true;
 }
 if(!auth&&!u.search&&['fetch','xhr'].includes(kind)&&['POST','PUT','PATCH'].includes(method)
    &&path!==policy.graphql&&path!==policy.loginPost&&!policy.loginSteps?.includes(path)
    &&edits?.has(method+' '+path))return true;
 if(method!=='POST'||!['fetch','xhr'].includes(kind))return false;
 if(path!==policy.graphql&&!u.search){
  if(auth&&(policy.loginPost===path||Array.isArray(policy.loginSteps)&&policy.loginSteps.includes(path)))return true;
  if(Array.isArray(policy.readPost)&&policy.readPost.includes(path))return true;
 }
 if(policy.graphql!==path||u.search||!/^application\/json\b/i.test(q.headers()['content-type']||''))return false;
 try{
  const obj=JSON.parse(q.postData());
  if(!obj||typeof obj.query!=='string'||obj.query.length>131072||
    Object.keys(obj).some(k=>!['operationName','query','variables'].includes(k)))return false;
  const doc=parse(obj.query,{maxTokens:12000});
  const ops=doc.definitions.filter(x=>x.kind==='OperationDefinition');
  if(ops.length!==1||doc.definitions.some(x=>!['OperationDefinition','FragmentDefinition'].includes(x.kind)))return false;
  if(ops[0].operation==='query')return policy.query===true;
  return auth&&ops[0].operation==='mutation'&&
    createHash('sha256').update(obj.query).digest('hex')===policy.loginHash;
 }catch{return false;}
}
module.exports={allow};
