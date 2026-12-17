// @vitest-environment jsdom
import { createApp, h, nextTick } from 'vue';
import { afterEach, expect, it, vi } from 'vitest';
import PythonRunParameters from './PythonRunParameters.vue';

let app;
afterEach(() => { app.unmount(); document.body.innerHTML = ''; });
function mount() {
  const apply = vi.fn(), close = vi.fn();
  HTMLDialogElement.prototype.showModal = function () { this.open = true; };
  app = createApp({render:()=>h(PythonRunParameters,{
    initial:'params', params:'{"limit":25}', schema:'{}', selected:'',
    files:[{id:'a',fileName:'a.csv',status:'AVAILABLE'}], onApply:apply, onClose:close
  })});
  app.mount(document.createElement('div'));
  const dialog = document.querySelector('dialog');
  const click = label => [...dialog.querySelectorAll('button')].find(b=>b.textContent.includes(label)).click();
  return {apply,close,dialog,click};
}

it('binds a file without replacing the other parameters', async () => {
  const {dialog,click,apply} = mount();
  const select = dialog.querySelector('select');
  select.value = 'a';
  select.dispatchEvent(new Event('change'));
  await nextTick();
  click('应用参数');
  expect(JSON.parse(apply.mock.calls[0][0].params)).toEqual({limit:25,source_file:'a'});
});

it('blocks invalid schema even from the other tab and discards the draft on cancel', async () => {
  const {dialog,click,apply,close} = mount();
  click('输入 Schema');
  await nextTick();
  const area = dialog.querySelector('textarea');
  area.value = '[]';
  area.dispatchEvent(new Event('input'));
  await nextTick();
  click('本次运行参数');
  await nextTick();
  click('应用参数');
  await nextTick();
  expect(dialog.querySelector('textarea').getAttribute('aria-invalid')).toBe('true');
  click('取消');
  expect(close).toHaveBeenCalledOnce();
  expect(apply).not.toHaveBeenCalled();
});
