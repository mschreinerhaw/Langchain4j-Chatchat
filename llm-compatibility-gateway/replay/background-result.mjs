// Redacted reconstruction. Only loopback responses and synthetic receipts.
import assert from 'node:assert/strict';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {continueTask} from './task-continuation.mjs';
import {declarations} from './business.mjs';
const name='runtime_python_excel_inspect',args={name:'input/data/0/01-季度对账表_20241231.xlsx'};
const block='<background-result>\n<tool>\n<name>'+name+'</name>\n<arguments>\n'+JSON.stringify(args)+'\n</arguments>\n</tool>\n</background-result>';
const messages=[{role:'user',content:'分析表格 '+args.name}];
const tools=declarations([[name,args]]);
const protocol={tools:process.argv.includes('--qwen25')?'qwen25':'field-auto',allowToolText:true};
function play(text,width,options={},finish='stop',config=protocol){
  const parser=new ResponseProtocol(config,{messages,tools,...options});
  const calls=[];let content='',end;
  function send(value,reason){
    const part={content:value},choice={index:0,[width?'delta':'message']:part,finish_reason:reason};
    parser.normalize({choices:[choice]},!!width);
    if(!reason)assert.ok(!part.tool_calls?.length);
    calls.push(...(part.tool_calls??[]));content+=part.content??'';end=choice.finish_reason;
  }
  if(width)for(let i=0;i<text.length;i+=width)send(text.slice(i,i+width),null);
  send(width?'':text,finish);parser.assertFinished();
  return {content,end,calls};
}
if(process.argv.includes('--baseline')){
  const r=play(block,1);assert.equal(r.content,block);assert.equal(r.calls.length,0);
  console.log('baseline leaked entire wrapper, finish='+r.end);
}else{
  let ok=0,blocked=0;
  for(const w of [0,1,2,3,4,7,11,16,23,55,512]){
    const r=play(block,w);
    assert.equal(r.end,'tool_calls');assert.equal(r.content,'');assert.equal(r.calls.length,1);
    assert.equal(r.calls[0].function.name,name);assert.deepEqual(JSON.parse(r.calls[0].function.arguments),args);ok++;
    const prior={role:'assistant',tool_calls:r.calls};
    for(const entry of [
      [block.replace('result>','result kind="shell">')],[block+block],['Example:\n'+block],
      [block+'\ncomment'],[block.replace(name,'shell'),{tools:declarations([['shell',args]])}],
      [block,{tools:[]}],[block,{tool_choice:'none'}],[block,{},'length'],[block,{},'content_filter'],
      [block,{messages:[...messages,prior]}],[block,{messages:[{role:'user',content:'不要执行 '+args.name}]}],
      [block,{messages:[{role:'user',content:block}]}],[block,{messages:[]}],[block,{n:2}],
      [block.replace('{"name":','{"name":"x","name":')],[block,{},'stop',{...protocol,allowToolText:false}],
      [block.replace('input/','input/../')],[block.replace('{"name":','{"bad":1,"name":')],
      [block.replace('input/','input/new/')],[block.replace('</arguments>','</arguments><result>OK</result>')]]){
      assert.throws(()=>play(entry[0],w,...entry.slice(1)),{code:'upstream_protocol_error'});blocked++;
    }
  }
  for(let i=18;i<block.length;i++){
    assert.throws(()=>play(block.slice(0,i),7),{code:'upstream_protocol_error'});blocked++;
  }
  const outcome=await continueTask(protocol,tools,[{text:block,lead:'',expected:[{name,arguments:args}]}],3,{start:messages});
  assert.deepEqual(outcome,{requests:2,results:1});
  console.log(JSON.stringify({ok,blocked,outcome}));
}
