// @vitest-environment jsdom
import { createApp, h, nextTick, ref } from 'vue';
import { expect, it } from 'vitest';
import StudioExecutionEvents from './StudioExecutionEvents.vue';

it('updates SQL and Python event summaries without displaying internal payloads', async () => {
  const events = ref([{ sequence:1, payload:JSON.stringify({nativeEventType:'tool.started',summary:'runtime_resources_workspace_metadata',args:'secret'}) }]);
  const node = document.createElement('div');
  const app = createApp({render:()=>h(StudioExecutionEvents, {events:events.value})});
  app.mount(node);
  expect(node.querySelector('summary').textContent).toContain('查询数据库元数据');
  events.value.push({sequence:2,summary:'OpenCode',payload:{nativeEventType:'model.request.completed'}},
    {sequence:3,payload:'{bad json'});
  await nextTick();
  expect(node.querySelector('summary').textContent).toContain('模型已响应');
  expect(node.textContent).not.toMatch(/secret|OpenCode|bad json/);
  app.unmount();
});
