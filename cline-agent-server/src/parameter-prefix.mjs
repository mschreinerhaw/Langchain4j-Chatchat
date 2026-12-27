// Accept an unambiguous prefix of a top-level object only. Never infer omitted bytes.
export function partialField(raw){
 try{
  if(typeof raw!=='string'||raw.length>262144)return;
  let i=0;
  const skip=()=>{while(i<raw.length&&/\s/.test(raw[i]))i++;};
  function quoted(){
   const begin=i++;
   for(;i<raw.length;i++){
    if(raw[i]==='\\'){i++;continue;}
    if(raw[i]==='"')return JSON.parse(raw.slice(begin,++i));
   }
  }
  skip();if(raw[i++]!=='{')return;
  const prior=Object.create(null);
  while(i<raw.length){
   skip();if(raw[i]!=='"')return;
   const field=quoted();
   if(!field||!/^[\w.-]{1,100}$/.test(field)||Object.hasOwn(prior,field)||
     /password|secret|token|credential|cookie|authorization|api.?key|__proto__|constructor|prototype/i.test(field))return;
   skip();if(raw[i++]!==':')return;
   skip();const start=i;
   if(raw[i]==='"'){
    const value=quoted();
    if(value===undefined){
     let text=raw.slice(start+1);
     for(let n=0;n<=6&&n<text.length;n++){
      try{
       const prefix=JSON.parse('"'+text.slice(0,text.length-n)+'"');
       if(prefix.isWellFormed()&&prefix.length)return {field,prefix,prior,kind:'string'};
      }catch{}
     }
     return;
    }
    prior[field]=value;
   }else{
    const stack=[];
    while(i<raw.length){
     const c=raw[i];
     if(c==='"'){quoted();continue;}
     if(c==='['||c==='{')stack.push(c==='['?']':'}');
     if(c===']'||c==='}'){
      if(!stack.length||stack.pop()!==c)return;
     }
     if(c===','&&!stack.length)break;
     i++;
    }
    if(stack.length)return {field,prefix:raw.slice(start),prior,kind:'json'};
    prior[field]=JSON.parse(raw.slice(start,i));
   }
   skip();if(raw[i++]!==',')return;
  }
 }catch{}
}
