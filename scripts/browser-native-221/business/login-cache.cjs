// Process-local Playwright state. Task IDs still isolate browser contexts and downloads.
function createLoginCache(seconds,now=Date.now){
 const ttl=Number.isInteger(seconds)&&seconds>0?Math.min(seconds,600)*1000:0;
 const cache=new Map();
 function forRequest({loginScope,template,revision,asset,nativeTests}){
  if(!ttl||nativeTests||asset.loginMode!=='PASSWORD'||!Array.isArray(loginScope)||loginScope.length!==4||
    !loginScope.slice(0,2).every(v=>typeof v==='string'&&v.trim())||!template||!revision||!asset.id||!asset.revision)return null;
  const key=JSON.stringify([loginScope,template,revision,asset.id,asset.revision,asset.url]);
  return {
   get(){
    const entry=cache.get(key);
    if(entry&&now()<entry.expires)return entry.state;
    cache.delete(key);
   },
   put(state){
    if(!state.cookies?.length||JSON.stringify(state).length>128000)return;
    cache.delete(key);
    if(cache.size>=32)cache.delete(cache.keys().next().value);
    const entry={state,expires:now()+ttl};
    cache.set(key,entry);
    setTimeout(()=>{if(cache.get(key)===entry)cache.delete(key);},ttl).unref();
   },
   clear(){cache.delete(key);}
  };
 }
 return {forRequest};
}
module.exports={createLoginCache};
