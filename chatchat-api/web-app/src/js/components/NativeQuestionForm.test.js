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
