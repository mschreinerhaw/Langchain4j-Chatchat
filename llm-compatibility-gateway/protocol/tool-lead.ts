import type {Call} from './native-envelope.js';

// Inspect only the preamble. Never rewrite forwarded content, arguments or
// reasoning. Ambiguous language and malformed markup must fail closed.
const unsafe=/[<>]|~~~|[\u0000-\u0008\u000b\u000c\u000e-\u001f\u007f\u200b-\u200f\u202a-\u202e\u2060-\u206f\ufeff]|\b(?:examples?|samples?|illustrations?|demonstrations?|hypothetical|pseudocode|mock|never|not|no|avoid|skip|forbidden|without|refrain|cannot|stop|cancel|disabled|don['’]?t|won['’]?t|can['’]?t|shouldn['’]?t|mustn['’]?t)\b|示例|例如|举例|如下|演示|伪代码|禁止|切勿|请勿|勿执行|勿调用|不要|不得|无需|无须|严禁|避免|暂停|取消|不必|不可|不能|别(?:再)?(?:调用|运行|执行)|不(?:会|要|应|能|允许|再|可|需|用|应该|需要|打算|会再)?(?:调用|运行|执行|使用|触发)|仅供|假设/iu;
const narration=/^(?:(?:i(?:['’]m| am)|we(?:['’]re| are))\s+)?(?:checking|analyzing|analysing|inspecting|comparing|reading|reviewing|processing|examining|loading|selecting|searching|looking|using)\b|^(?:我(?:们)?)?(?:正在|将要|接下来将)/iu;
const quotes:Record<string,string>={'"':'"','“':'”','\x60':'\x60'};
const plain=/^[\p{L}\p{N}_][\p{L}\p{N}_ .-]{0,159}$/u;

export function forbiddenIntent(text:string):boolean {
  const review=text.normalize('NFKC').replace(/[*_\x60]/g,' ');
  return unsafe.test(review)||unsafe.test(review.replace(/\s+/gu,''))||
     /\b(?:quoted?|said|says|simulate|demonstrate|ignore|fictional|hypothetically|documentation|illustrative|hypothetical|demonstration|syntax|pseudo-?code|here (?:is|are) (?:an? |the )?(?:call|tool|command|snippet)|following (?:call|command|snippet)|verbatim|transcript|preview|template|literal|illustrate)\b|以下是|下面是|引用|原文|模拟|仅展示|不予|不进行|不触发|请忽略|样例|演示|仅供|格式示意|模板示意/iu.test(review);
}

// V6: language is used only as a conservative veto. Labels never need to
// match arguments. Markdown fences, instructions and examples are not calls.
export function executionContext(text:string):boolean {
  // The boundary is a standalone tool line. Markdown allows up to three
  // spaces of indentation. A colon belongs to the preceding sentence.
  if(text.length>32768 || !/\n {0,3}$/.test(text))return false;
  if(forbiddenIntent(text))return false;
  const pairs:Record<string,string>={'"':'"','“':'”','‘':'’','「':'」','『':'』','\x60':'\x60',"'":"'"};
  for(const line of text.split(/\r?\n/u)){
    if(!line.trim())continue;
    if(/^(?: {4}|[ \t]*\t)|~~~/u.test(line))return false;
    let close='',start=0;
    for(let i=0;i<line.length;i++){
      const c=line[i];
      if((c==="'"||c==='’')&&/[\p{L}\p{N}]/u.test(line[i-1]??'')&&/[\p{L}\p{N}]/u.test(line[i+1]??''))continue;
      if(close){
        if(c===close){
          if(!line.slice(start,i).trim())return false;
          close='';
        }else if(/[{};\x60<>]/u.test(c)||(close==='\x60'&&/[()]/u.test(c))||c===')'&&line[i-1]==='(')return false;
      }else if(pairs[c]){
        close=pairs[c];start=i+1;
      }else if(/[”’」』]/u.test(c))return false;
    }
    if(close)return false;
  }
  return true;
}

export function safeLead(text:string,calls:Call[]):boolean{
  if(!text.trim())return true;
  if(!executionContext(text))return false;
  const normalized=text.normalize('NFKC').replace(/[*_~\x60]/g,' ');
  if(unsafe.test(normalized)||unsafe.test(normalized.replace(/\s+/gu,'')))return false;
  const strings=new Set<string>(),words=new Set<string>(calls.map(c=>c[0]));
  if(/["“\x60]/.test(text)){
    for(const [,args] of calls){
      for(const value of Object.values(JSON.parse(args))){
        if(typeof value!=='string')continue;
        strings.add(value);
        for(const token of value.matchAll(/[\p{L}\p{N}_]+/gu)){
          if(words.size>=4096)break;
          words.add(token[0]);
        }
      }
    }
  }
  for(const line of text.split(/\r?\n/)){
    if(!line.trim())continue;
    if(/^(?: {4}|\t)/u.test(line))return false;
    const source=line.replace(/\b([A-Za-z]+)['’](ll|ve|re|m|s|d|t)\b/gi,'$1$2').replace(/\bx\d+'x\d+\b/g,'word');
    // A group of labels is scoped to one sentence. A matched argument cannot
    // authorize quotes in the next sentence or on another line.
    let start=0,labels=0,matched=false,unbound=false;
    const valid=(end:number)=>!unbound||matched||narration.test(source.slice(start,end).trim());
    for(let i=0;i<source.length;i++){
      const ch=source[i];
      if(/[。！？!?;；]|\./u.test(ch)){
        if(!valid(i))return false;
        start=i+1;labels=0;matched=false;unbound=false;
        continue;
      }
      if(/['‘’”]/u.test(ch))return false;
      const close=quotes[ch];
      if(!close)continue;
      const end=source.indexOf(close,i+1);
      if(end<0||end-i>161||++labels>32||!source.slice(start,i).trim())return false;
      const value=source.slice(i+1,end);
      const title=ch!=='\x60'&&
        /^[\p{L}\p{M}\p{N}_ .()（）%％·、，&+\-]+$/u.test(value)&&!/[（(]\s*[）)]/u.test(value);
      if((!title&&!plain.test(value))||value!==value.trim())return false;
      if(ch!=='“'&&!narration.test(source.slice(start,i).trim())&&(!/\s/.test(source[i-1])||!/[\s,.!?:，。！？、：]/u.test(source[end+1]??' ')))return false;
      if(ch==='\x60'){
        if(!/^[\p{L}_][\p{L}\p{N}_-]{0,127}$/u.test(value))return false;
        if(!words.has(value)&&!narration.test(source.slice(start,i).trim()))return false;
      }else if(strings.has(value))matched=true;
      else if(!/\.[\p{L}\p{N}]{1,16}$/u.test(value))unbound=true;
      i=end;
    }
    if(!valid(source.length))return false;
  }
  return true;
}
