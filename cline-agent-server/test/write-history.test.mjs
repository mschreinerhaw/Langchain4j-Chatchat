import {createHash} from 'node:crypto';
import test from 'node:test';
import assert from 'node:assert/strict';
import {reviewWriteHistory} from '../src/write-history.mjs';
import {modelReceipt} from '../src/model-receipt.mjs';

const tools=[{type:'function',function:{name:'write',parameters:{required:['path','content']}}}];
const error='Invalid arguments for tool "write":\n- path: Missing key\n- content: Missing key';
const pair=(id,content=error,args='{}')=>[
 {role:'assistant',content:null,tool_calls:[{id,function:{name:'write',arguments:args}}]},
 {role:'tool',tool_call_id:id,content}
];

test('empty write repeats fold only in request, retaining exact newest evidence and previous user turns',()=>{
 const messages=[...pair('past'),{role:'user',content:'report'},...pair('first'),...pair('second',JSON.stringify({error:{type:'tool.execution',message:error},content:[]})),...pair('last')];
 const original=structuredClone(messages),body={messages,tools};
 const result=reviewWriteHistory(body,new Map([['last',{state:'EMPTY_OBJECT'}]]));
 assert.equal(result.folded,2);
 assert.equal(result.wireState,'EMPTY_OBJECT');
 assert.deepEqual(body.messages.slice(1),[...original.slice(0,3),...original.slice(-2)]);
 assert.match(body.messages[0].content,/"path".*"content"/);
 assert.deepEqual(messages,original);
});

test('preserves parallel calls, mismatched IDs, partial arguments, successful writes and analysis text',()=>{
 const parallel=pair('both');parallel[0].tool_calls.push(pair('other')[0].tool_calls[0]);
 const mismatch=pair('one');mismatch[1].tool_call_id='two';
 const text=pair('analysis');text[0].content='important';
 const messages=[...parallel,...mismatch,...text,...pair('p',error,'{"path":"a"}'),...pair('ok','saved'),...pair('last')];
 const body={messages,tools};
 assert.equal(reviewWriteHistory(body).folded,0);
 assert.deepEqual(body.messages.slice(1),messages);
 assert.equal(reviewWriteHistory({messages,tools:[]}),undefined);
});

test('truncated calls and empty objects have separate recovery evidence',()=>{
 const body={tools,messages:[...pair('a'),...pair('t','The tool call was not executed because the output token limit. Input excerpt: unique'),...pair('b','The tool call was not executed because the output token limit (stop reason: length)')]};
 assert.equal(reviewWriteHistory(body).kind,'OUTPUT_LIMIT');
 assert.match(body.messages[0].content,/output limit/);
 assert.match(body.messages[4].content,/unique/);
});

test('wire observations distinguish empty, fragmented and malformed input without retaining contents',()=>{
 const events=[],body={tools,messages:[],stream:true};
 const r=modelReceipt({body,request:JSON.stringify(body),model:'test',emit:(_,data)=>events.push(data)});
 for(const [index,args] of [[0,'{}'],[1,'{"path":"secret",'],[2,'{"path":'],[1,'"content":"private"}']]){
  const call={index,id:'c'+index,function:{name:args.startsWith('{')?'write':undefined,arguments:args}};
  r.observe(Buffer.from('data: '+JSON.stringify({choices:[{index:0,delta:{tool_calls:[call]}}]})+'\n\n'));
 }
 r.observe(Buffer.from('data: {"choices":[{"index":0,"delta":{},"finish_reason":"length"}]}\n\ndata: [DONE]\n\n'));
 r.finish({httpStatus:200});
 assert.deepEqual(events.at(-1).requestContext.writeCalls.map(c=>c.state),['EMPTY_OBJECT','HAS_FIELDS','INVALID_JSON']);
 assert.doesNotMatch(JSON.stringify(events),/secret|private/);
});

test('exact native missing-key envelope matches the observed 219-byte receipt and collapses a long run',()=>{
 const content=JSON.stringify({error:{type:'tool.execution',message:error+
   '\n\nArguments provided:\n{}\n\nUpdate the arguments and call the tool again.'},content:[]});
 assert.equal(Buffer.byteLength(content),219);
 assert.equal(createHash('sha256').update(content).digest('hex'),'32aca5b9c9f9a09acdf9a5d377db9bf3b323076490cb090df7ade53ab691c43a');
 const body={tools,messages:Array.from({length:30},(_,i)=>pair('c'+i,content)).flat()};
 assert.equal(reviewWriteHistory(body).folded,29);
 assert.equal(body.messages.length,3);
 assert.equal(body.messages.at(-1).content,content);
 assert.equal(body.messages.at(-1).tool_call_id,'c29');
});
