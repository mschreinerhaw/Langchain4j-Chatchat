// Expectations come from the fixture writer, never from parser output.
import assert from 'node:assert/strict';
import {ResponseProtocol} from '../dist/protocol/compat.js';
import {Shadow} from '../dist/server/shadow.js';
import {declarations,render} from './business.mjs';
const expected=[['lookup',{city:'北京'}]];
const payload={tools:declarations(expected)};
const cfg={tools:'adaptive',allowToolText:true};
const formats=['qwen-json','qwen','deepseek','deepseek-v4','deepseek-v41','glm'];
function play(parser,text,width){
  let content='',calls=[];
  function frame(content,finish_reason){
    const delta={content};
    parser.normalize({choices:[{index:0,delta,finish_reason}]},true);
    if(!finish_reason)assert.equal(delta.tool_calls,undefined);
    for(const c of delta.tool_calls??[])calls.push([c.function.name,JSON.parse(c.function.arguments)]);
    return delta.content??'';
  }
  for(let i=0;i<text.length;i+=width)content+=frame(text.slice(i,i+width),null);
  content+=frame('','stop');
  parser.assertFinished();
  return {content:content.trim(),calls};
}
let accepted=0,blocked=0;
for(const format of formats){
  const block=format==='glm'?'<tool_call>lookup<arg_key>city</arg_key><arg_value>北京</arg_value></tool_call>':render(format,expected);
  for(const width of [1,7,53,999]){
    for(const text of ['列名“合计”、“总额”、资产净值与‘年度’。','For Q1: `data` and "profit %".','文件《明细》 /「区域」「财务」','一、检查\n二、汇总。',"Q4's input and 2026's budget.",'🧮 Inspect **data** and `worksheet`.']){
      assert.deepEqual(play(new ResponseProtocol(cfg,payload),text+'\n'+block,width),{content:text,calls:expected},format);
      accepted++;
    }
    for(const input of ['Never run.\n'+block,'Do **not** invoke.\n'+block,'以下是示例。\n'+block,'请勿调用。\n'+block,'仅供引用。\n'+block,
        'Broken “name\n'+block,block.slice(0,-2),block+'\n'+block]){
      assert.throws(()=>play(new ResponseProtocol(cfg,payload),input,width),{code:'upstream_protocol_error'},format);
      blocked++;
    }
    for(const tools of ['field-auto','adaptive']){
      if(tools==='field-auto'&&!['qwen','qwen-json','deepseek-v4'].includes(format))continue;
      const mixed=()=>new ResponseProtocol({tools,allowToolText:true},payload);
      for(const lead of ['I will inspect the workbook:\n','正在检查“财务（合计）”：\r\n  ']){
        assert.deepEqual(play(mixed(),lead+block,width),{content:lead.trim(),calls:expected});
      }
      for(const lead of ['The following command:\n','Here is a call:\n','请勿执行：\n','示例：\n','I will inspect:\n    ','Inspecting "run()":\n']){
        assert.throws(()=>play(mixed(),lead+block,width),{code:'upstream_protocol_error'});
      }
    }
    const shadow=new Shadow({tools:'openai'},payload);
    assert.deepEqual(play(shadow,block,width),{content:block,calls:[]});
    assert.equal(shadow.outcome(true),'different');
    const invalid=new Shadow({tools:'openai'},payload);
    assert.deepEqual(play(invalid,block.slice(0,-1),width),{content:block.slice(0,-1),calls:[]});
    assert.equal(invalid.outcome(true),'rejected');
  }
}
for(const value of ['plain','role','message']){
  const s=new Shadow({tools:'openai'},payload);
  assert.deepEqual(play(s,value,2),{content:value,calls:[]});
  assert.equal(s.outcome(true),'same');
  assert.equal(s.outcome(false),'incomplete');
}
console.log(JSON.stringify({accepted,blocked,formats}));
