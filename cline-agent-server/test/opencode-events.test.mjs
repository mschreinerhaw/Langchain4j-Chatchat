import assert from 'node:assert/strict';
import test from 'node:test';
import {openCodeSessionScope,openCodeTextEvents} from '../src/opencode-events.mjs';

test('OpenCode emits replacement previews before authoritative native text',()=>{
 const events=[];
 const relay=openCodeTextEvents((type,{event})=>events.push({type,...event}));
 const data={sessionID:'ses_root',assistantMessageID:'msg_answer',ordinal:0};
 relay({type:'session.text.delta',data:{...data,delta:'first'}},0);
 relay({type:'session.text.delta',data:{...data,delta:' second'}},100);
 relay({type:'session.reasoning.delta',data:{...data,delta:'private'}},800);
 relay({type:'session.text.delta',data:{...data,delta:' third'}},900);
 relay({type:'session.text.ended',data:{...data,text:'authoritative'}},1000);
 assert.deepEqual(events.map(({type,part,text})=>[type,part,text]),[
  ['content_preview','ses_root:msg_answer:0','first'],
  ['content_preview','ses_root:msg_answer:0','first second third'],
  ['content_end','ses_root:msg_answer:0','authoritative'],
 ]);
});

test('completed thoughts are distinct from answers and omit native metadata',()=>{
 const events=[];
 const relay=openCodeTextEvents((type,{event})=>events.push(event));
 const data={sessionID:'ses_root',assistantMessageID:'msg_test',ordinal:2,text:'Checking totals',native:{signature:'private'}};
 relay({type:'session.reasoning.ended',data});
 relay({type:'session.reasoning.ended',data:{...data,ordinal:-1}});
 assert.deepEqual(events,[{type:'content_end',contentType:'opencode_thought',part:'ses_root:msg_test:2',text:'Checking totals'}]);
});

test('OpenCode observes only the root and descendants announced by native Session events',()=>{
 const scope=openCodeSessionScope('ses_root');
 assert.equal(scope({type:'session.created',data:{sessionID:'ses_unrelated',parentID:'ses_other'}}),false);
 assert.equal(scope({type:'session.tool.called',data:{sessionID:'ses_unrelated',parentID:'ses_root'}}),false);
 assert.equal(scope({type:'session.created',data:{sessionID:'ses_child',parentID:'ses_root'}}),true);
 assert.equal(scope({type:'session.forked',data:{sessionID:'ses_fork',parentID:'ses_child'}}),false);
 assert.equal(scope({type:'session.tool.called',data:{sessionID:'ses_fork'}}),false);
 assert.equal(scope({type:'session.created',data:{sessionID:'ses_grandchild',parentID:'ses_child'}}),true);
 assert.equal(scope({type:'session.tool.called',data:{sessionID:'ses_grandchild'}}),true);
 assert.equal(scope({type:'session.tool.called',data:{sessionID:'ses_unrelated'}}),false);
});
