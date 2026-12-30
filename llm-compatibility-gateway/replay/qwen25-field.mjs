// Screenshot-derived structure, synthetic paths. No tools or external requests.
import assert from 'node:assert/strict';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {render,declarations} from './business.mjs';
import {continueTask} from './task-continuation.mjs';
const entries=[['runtime_python_analysis_catalog',{}],['read',{path:'input/data/1/source.jsonl'}],
 ['read',{path:'input/data/5/manifest.json'}],['runtime_python_excel_inspect',{name:'input/attachments/01-测试.xlsx'}]];
const raw=render('qwen25',entries),tools=declarations(entries);
const config={tools:'qwen25',allowToolText:true};
function play(width,content,thought='',overrides={},reason='stop',cfg=config){
 const proto=new ResponseProtocol(cfg,{tools,...overrides}),calls=[];
 let text='',thinking='',finish;
 function send(value,r,end){
   const delta={content:value,...(r?{reasoning_content:r}:{})};
   const choice={index:0,[width?'delta':'message']:delta,finish_reason:end};
   proto.normalize({choices:[choice]},!!width);
   if(!end)assert.ok(!delta.tool_calls?.length);
   for(const c of delta.tool_calls??[])calls.push([c.function.name,JSON.parse(c.function.arguments)]);
   text+=delta.content??'';thinking+=delta.reasoning_content??'';finish=choice.finish_reason;
 }
 if(width){
   for(let i=0;i<thought.length;i+=width)send('',thought.slice(i,i+width),null);
   for(let i=0;i<content.length;i+=width)send(content.slice(i,i+width),'',null);
   send('','',reason);
 }else send(content,thought,reason);
 proto.assertFinished();return {text:text.trim(),thinking,calls,finish};
}
const mixed='I will inspect these inputs:\n'+raw;
if(process.argv.includes('--baseline')){
 assert.throws(()=>play(1,mixed),{code:'upstream_protocol_error'});
 assert.throws(()=>play(1,'<think>'+raw+'</think>\n'+raw),{code:'upstream_protocol_error'});
 assert.equal(play(1,'',raw).calls.length,0);
 console.log('Old qwen25 rejected mixed and thought + body. Thought-only was empty.');
}else{
 let accepted=0,blocked=0;
 for(const w of [0,1,2,4,7,13,59,1024]){
   for(const [content,field,lead,thinking] of [[raw,'','',''],[mixed,'','I will inspect these inputs:',''],
     [' \n<think>'+raw+'</think>\n'+raw,'','',raw],[raw,raw,'',raw]]){
      assert.deepEqual(play(w,content,field),{text:lead,thinking,calls:entries,finish:'tool_calls'});accepted++;
   }
   assert.deepEqual(play(w,'Complete',raw),{text:'Complete',thinking:raw,calls:[],finish:'stop'});
   for(const args of [['',raw],['<think>'+raw+'</think>'],['<think>'+raw],['Example\n'+raw],
     ['Do not run:\n'+raw],[raw.slice(0,-4)],[raw+raw],[raw,'',{tool_choice:'none'}],
     [raw,'',{parallel_tool_calls:false}],[raw,'',{},'length'],[raw,'',{tools:declarations([...entries,['read',{filePath:'a'}]])}],
     [mixed,'',{},'stop',{...config,allowToolText:false}]]){
       assert.throws(()=>play(w,...args),{code:'upstream_protocol_error'});blocked++;
   }
 }
 const expected=entries.map(([name,args])=>({name,arguments:args}));
 const result=await continueTask(config,tools,[{text:mixed,expected}]);
 assert.deepEqual(result,{requests:2,results:4});
 console.log(JSON.stringify({accepted,blocked,result}));
}
