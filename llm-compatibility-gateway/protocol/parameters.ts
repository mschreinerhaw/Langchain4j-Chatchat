import { z } from 'zod';
import { isObject, type JsonObject } from './rules.js';

export const fields = {
  temperature: z.number().min(0).max(2),
  top_p: z.number().min(0).max(1),
  top_k: z.number().int().min(-1),
  min_p: z.number().min(0).max(1),
  frequency_penalty: z.number().min(-2).max(2),
  presence_penalty: z.number().min(-2).max(2),
  seed: z.number().int(),
  reasoning_effort: z.enum(['none', 'minimal', 'low', 'medium', 'high', 'xhigh']),
  enable_thinking: z.boolean(),
  'chat_template_kwargs.enable_thinking': z.boolean(),
  thinking_budget: z.number().int().nonnegative(),
  max_tokens: z.number().int().positive(),
  max_completion_tokens: z.number().int().positive(),
};
export const names = Object.keys(fields) as (keyof typeof fields)[];
export const outputField = (name: string) => name === 'max_tokens' || name === 'max_completion_tokens';
export const parametersSchema = z.array(z.strictObject({
  name: z.enum(names), mode: z.enum(['default', 'override', 'cap']),
  value: z.union([z.number(), z.boolean(), z.string().max(24)]),
})).max(names.length).superRefine((items, ctx) => {
  const seen = new Set<string>();
  items.forEach(({name, mode, value}, i) => {
    const key = outputField(name) ? 'output' : name;
    const issue = (message: string) => ctx.addIssue({code:'custom', path:[i], message});
    if (seen.has(key)) issue('参数重复或输出字段冲突');
    seen.add(key);
    if (!fields[name].safeParse(value).success) issue(name + ' 的类型或范围无效');
    if (outputField(name) ? mode === 'override' : mode === 'cap') issue('不支持该参数策略');
  });
});

export function applyParameters(body: JsonObject, items: z.infer<typeof parametersSchema> | undefined,
  maximum: number | undefined, original: JsonObject): JsonObject {
  if (!items?.length) return body;
  const out = {...body};
  for (const {name, mode, value} of items) {
    if (outputField(name)) {
      const keys = ['max_tokens', 'max_completion_tokens', 'max_output_tokens'];
      const present = keys.filter(k => Object.hasOwn(out, k));
      if (mode === 'default' && present.length) continue;
      const limits = keys.flatMap(k => [original[k], out[k]]).filter(v => v != null);
      if (limits.some(v => typeof v !== 'number' || !Number.isSafeInteger(v) || v < 1))
        throw Error('Invalid output limit');
      const cap = Math.min(Number(value), maximum ?? Infinity, ...limits.map(Number));
      for (const k of present.length ? present : [name]) out[k] = cap;
    } else if (name === 'chat_template_kwargs.enable_thinking') {
      const nested = out.chat_template_kwargs ?? {};
      if (!isObject(nested)) throw Error('Expected chat_template_kwargs object');
      if (mode === 'override' || !Object.hasOwn(nested, 'enable_thinking'))
        out.chat_template_kwargs = {...nested, enable_thinking: value};
    } else if (mode === 'override' || !Object.hasOwn(out, name)) out[name] = value;
  }
  return out;
}
