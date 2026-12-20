// @vitest-environment jsdom
import { createApp, h, nextTick, ref } from 'vue';
import { Blob } from 'node:buffer';
import { it, expect, vi } from 'vitest';
import ReportFiles from '../../components/ReportFiles.vue';

it('browses bounded sheets without a download grant and keeps the download action disabled', async()=>{
  const host=document.createElement('div');
  const file={fileName:'table.xlsx',size:100,id:'file',runId:'run',taskId:'task'};
  const download=vi.fn(), allowed=ref(false);
  const fetch=vi.fn(async()=>({
    ok:true,headers:new Headers({'content-type':'application/json;charset=UTF-8'}),
    blob:async()=>new Blob([JSON.stringify({sheet:'Q',rows:[['<img src=x>','12']]})])
  }));
  vi.stubGlobal('fetch',fetch);
  const app=createApp({render:()=>h(ReportFiles,{files:[file],allowed:allowed.value,onDownload:download})});
  try {
    app.mount(host);
    const drawer=host.querySelector('.files-drawer'), preview=host.querySelector('.file-preview');
    for(const dialog of [drawer,preview]){
      dialog.showModal=()=>{dialog.open=true;};
      dialog.close=()=>{dialog.open=false;};
    }
    const trigger=host.querySelector('.files-trigger');
    expect(trigger.textContent.trim()).toBe('');
    expect(trigger.querySelector('svg')).not.toBeNull();
    expect(trigger.getAttribute('aria-label')).toContain('1 个文件');
    expect(trigger.title).toContain('查看会话文件（1）');
    trigger.click();
    expect(drawer.open).toBe(true);
    expect(preview.open).toBe(false);
    const button=host.querySelector('.file-download');
    expect(button.disabled).toBe(true);
    button.click();
    expect(download).not.toHaveBeenCalled();
    host.querySelector('.file-open').click();
    await vi.waitFor(()=>expect(host.querySelector('td')?.textContent).toBe('<img src=x>'));
    expect(host.querySelector('img')).toBeNull();
    expect(fetch.mock.calls[0][0]).toBe('/api/v1/coding/tasks/runs/run/task/delivery/file/content?preview=true');
    expect(preview.open).toBe(true);
    expect(preview.querySelector('.file-download').disabled).toBe(true);
    preview.dispatchEvent(new Event('cancel',{cancelable:true}));
    await nextTick();
    expect(preview.open).toBe(false);
    expect(drawer.open).toBe(true);
    allowed.value=true;
    await nextTick();
    button.click();
    expect(download).toHaveBeenCalledWith(file);
  } finally {app.unmount();vi.unstubAllGlobals();}
});
