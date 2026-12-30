import { it, expect, vi } from 'vitest';
import form from './NativeQuestionForm.js';

function setup() {
  const respond = vi.fn().mockResolvedValue({});
  const question = { id:'frm_workflow_test', fields:[{key:'q0',type:'string',refreshable:true}] };
  return { ...form.setup({ question, respond }), respond };
}

it('image refresh never sends a partially typed reply', async () => {
  const ui = setup();
  ui.extra.q0='partial';
  await ui.submit(false,true);
  expect(ui.respond).toHaveBeenCalledWith({ id:'frm_workflow_test', dismiss:false, answer:{refresh:true} });
  expect(ui.extra.q0).toBeUndefined();
});

it('submits once and clears the verification input', async () => {
  const ui = setup();
  ui.extra.q0='Ab12';
  await Promise.all([ui.submit(false),ui.submit(false)]);
  expect(ui.respond).toHaveBeenCalledTimes(1);
  expect(ui.respond).toHaveBeenCalledWith({ id:'frm_workflow_test', dismiss:false, answer:{q0:'Ab12'} });
  expect(ui.extra.q0).toBeUndefined();
});

it('dismiss never includes a reply', async () => {
  const ui = setup();
  ui.extra.q0='partial';
  await ui.submit(true);
  expect(ui.respond).toHaveBeenCalledWith({ id:'frm_workflow_test', dismiss:true });
});

function analysis(type = 'string') {
  const respond = vi.fn().mockResolvedValue({});
  const question = {id:'frm_metrics', fields:[{key:'q0',type}]};
  return { ...form.setup({question, respond}), respond };
}

it('combines a decision with a reviewed excerpt and sends no file metadata', async () => {
  const ui = analysis();
  ui.selections.q0 = 'gross';
  const input = {files:[{name:'private.md', size:9, arrayBuffer:async()=>new TextEncoder().encode('rule text')}]};
  await ui.readExcerpt('q0', input);
  expect(ui.respond).not.toHaveBeenCalled();
  expect(input.value).toBe('');
  await ui.submit(false);
  expect(ui.respond).toHaveBeenCalledWith({id:'frm_metrics', dismiss:false,answer:{q0:'gross\n补充说明：rule text'}});
});

it.each(['string','multiselect'])('defers one item instead of cancelling or forwarding draft values (%s)', async type => {
  const ui = analysis(type);
  ui.extra.q0='private draft';
  ui.pending.q0=true;
  await ui.submit(false);
  const reply=ui.respond.mock.calls[0][0];
  expect(reply.dismiss).toBe(false);
  expect(Array.isArray(reply.answer.q0)).toBe(type==='multiselect');
  expect(String(reply.answer.q0)).toContain('待补充');
  expect(String(reply.answer.q0)).not.toContain('private draft');
});

it('preserves the draft after rejecting binary input and never truncates combined answers', async () => {
  const ui=analysis();
  ui.extra.q0='x'.repeat(2000);
  await ui.readExcerpt('q0',{files:[{name:'test.txt',size:1,arrayBuffer:async()=>new Uint8Array([255])}]});
  expect(ui.error.value).toContain('UTF-8');
  expect(ui.extra.q0).toHaveLength(2000);
  ui.selections.q0='one';
  await ui.submit(false);
  expect(ui.respond).not.toHaveBeenCalled();
});

it('keeps the response editable on transport failure',async()=>{
  const ui=analysis('multiselect');
  ui.selections.q0=['a','b'];
  ui.extra.q0='note';
  ui.respond.mockRejectedValueOnce(new Error('offline'));
  await ui.submit(false);
  expect(ui.settled.value).toBe(false);
  await ui.submit(false);
  expect(ui.respond.mock.calls[1][0].answer.q0).toEqual(['a','b','note']);
});
