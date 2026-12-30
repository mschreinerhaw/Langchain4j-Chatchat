import {expect,it} from 'vitest';
import {recommend,knownModels,referenceId,bundleSchema,savePreset} from '../protocol/model-limits.js';
const local={origin:'http://127.0.0.1:8172',chatPath:'/v1/chat/completions'};
const ali={...local,origin:'https://example.cn-beijing.maas.aliyuncs.com'};
it('recognizes complete paths and quantization suffixes without matching other variants',()=>{
  expect(referenceId('/models/DeepSeek-V4-Flash-Int8')).toBe('deepseek-v4-flash');
  expect(referenceId('Qwen/Qwen3.8-27B')).toBe('qwen3.8-27b');
  expect(referenceId('/models/Qwen3.6-35B-A3B-AWQ')).toBe('qwen3.6-35b-a3b');
  expect(referenceId('D:\\models\\Qwen3.8-27B-Q4_K_M.gguf')).toBe('qwen3.8-27b');
  expect(recommend(ali,'Qwen/Qwen3.8-27B')?.referenceOnly).toBe(true);
  for(const id of ['fake-qwen3.8-27b','qwen3.8-27b-v2','qwen3.8-27b-debug-awq','gpt-4o-mini','constructor'])
    expect(referenceId(id)).toBeUndefined();
});
it('isolates exact aliases and respects smaller endpoint limits',()=>{
  const a={id:'private',aliases:['custom'],contextWindow:32768,maxOutput:8192,budget:4096};
  const svc={...local,offlineLimits:[a]};
  expect(recommend(svc,'custom')).toMatchObject({contextWindow:32768,budget:4096,referenceOnly:false});
  expect(recommend(svc,'custom',[{id:'custom',context_length:16000,max_model_len:14000,max_output_tokens:2000}]))
    .toMatchObject({contextWindow:14000,maxOutput:2000,budget:2000});
  expect(recommend(local,'custom')).toBeUndefined();
  expect(recommend(svc,'Custom')).toBeUndefined();
  expect(savePreset([a],{id:'private',contextWindow:65536})[0].aliases).toEqual(['custom']);
  expect(()=>savePreset([a],{id:'custom',contextWindow:8000})).toThrow();
});
it('rejects malformed, duplicate, credential-bearing or unbounded imports',()=>{
  const good={id:'private',contextWindow:1024};
  for(const models of [[good,good],[{...good,aliases:['private']}],[{...good,maxOutput:2048}],
      [{...good,budget:1}],[{...good,apiKey:'test'}],[{...good,contextWindow:0}],Array(301).fill(good)]){
    expect(bundleSchema.safeParse({version:1,models}).success).toBe(false);
  }
  expect(bundleSchema.safeParse({version:2,models:[good]}).success).toBe(false);
});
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
