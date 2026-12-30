import {expect,it} from 'vitest';
import {recommend,knownModels} from '../protocol/model-limits.js';
const local={origin:'http://127.0.0.1:8172',chatPath:'/v1/chat/completions'};
const ali={...local,origin:'https://example.cn-beijing.maas.aliyuncs.com'};
it('matches the upstream id, not similar model names',()=>{
  expect(recommend(ali,'Qwen3.6-35B-A3B')).toMatchObject({contextWindow:262144,maxOutput:65536,referenceOnly:false});
  expect(recommend(ali,'qwen3.6-plus')?.contextWindow).toBe(1000000);
  expect(recommend(ali,'qwen4-35b-a3')).toBeUndefined();
  expect(knownModels(ali)).not.toContain('hy3');
});
it('does not apply cloud defaults to private deployments without confirmation',()=>{
  expect(recommend(local,'qwen3.8-27b')?.referenceOnly).toBe(true);
  expect(recommend(local,'qwen3.8-27b',[{id:'qwen3.8-27b',max_model_len:8192}])).toMatchObject({contextWindow:8192,maxOutput:undefined,budget:undefined});
  expect(recommend(local,'private',[{id:'private',context_length:32000,max_output_tokens:4096}])).toMatchObject({contextWindow:32000,maxOutput:4096});
});
it('keeps budgets within provider limits and separates embedding endpoints',()=>{
  expect(recommend(ali,'qwen3.8-27b',[{id:'qwen3.8-27b',max_output_tokens:4096}])?.budget).toBe(4096);
  expect(recommend({...local,origin:'https://tokenhub.tencentmaas.com'},'kimi-k3')?.name).toBe('max_completion_tokens');
  const vector={...local,chatPath:'/v1/embeddings'};
  expect(recommend(vector,'bge-small-zh-v1.5')).toMatchObject({contextWindow:512,maxOutput:undefined,budget:undefined});
  expect(recommend(vector,'qwen3.8-27b')).toBeUndefined();
});
