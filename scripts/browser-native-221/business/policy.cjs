const {parse}=require('graphql');
const {createHash}=require('node:crypto');

// Only administrator-reviewed origins, static paths and query transports.
// The data owner must review GET semantics and GraphQL resolver side effects.
function allow(q,entry,policy,auth){
 const u=new URL(q.url());
 if(u.origin!==entry.origin||u.username||u.password||u.pathname.includes('%'))return false;
 const path=u.pathname,method=q.method(),kind=q.resourceType();
 if(method==='GET'){
  if(path===entry.pathname&&kind==='document'&&!u.search)return true;
  if(['script','stylesheet','image','font','worker'].includes(kind)&&
     policy.static?.some(s=>s.startsWith('/')&&s.endsWith('/')&&s.length>1&&path.startsWith(s)))return true;
  return policy.read?.includes(path+u.search)===true;
 }
 if(method!=='POST'||!['fetch','xhr'].includes(kind))return false;
 if(auth&&policy.loginPost===path&&!u.search)return true;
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
