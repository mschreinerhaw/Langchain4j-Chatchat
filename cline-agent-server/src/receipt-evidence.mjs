import {createHash} from 'node:crypto';

// Compare failure evidence independently of native text/error wrappers. Never
// retain raw arguments, data, provider messages or stack traces in metadata.
export function failureEvidence(raw,depth=0){
 if(depth>4||!raw)return;
 if(typeof raw==='string'){
  if(raw.length>262144)return;
  const input=raw.trim().replace(/^Error:\s*/,'');
  try{return failureEvidence(JSON.parse(input),depth+1);}
  catch{
   const begin=input.indexOf('{'),end=input.lastIndexOf('}');
   if(begin>=0&&end>begin){
    try{return failureEvidence(JSON.parse(input.slice(begin,end+1)),depth+1);}catch{}
   }
   return;
  }
 }
 if(Array.isArray(raw))return raw.length===1?failureEvidence(raw[0],depth+1):undefined;
 if(typeof raw!=='object')return;
 const code=raw.errorCode??raw.code;
 if(typeof code==='string'&&/^[A-Z][A-Z0-9_]{1,63}$/.test(code)
    &&(raw.detail||raw.issue||raw.errorCode||raw.error)){
  const hash=createHash('sha256').update(JSON.stringify([code,raw.detail,raw.issue,
   raw.position,raw.recovery,raw.executed,raw.retryableInScope])).digest('hex');
  return {failureEvidenceSha256:hash};
 }
 for(const field of ['error','message','text','content','value']){
  const found=failureEvidence(raw[field],depth+1);
  if(found)return found;
 }
}
