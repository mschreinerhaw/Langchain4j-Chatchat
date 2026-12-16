// @vitest-environment jsdom
import {createApp, h, nextTick} from 'vue';
import {describe, it, expect, vi} from 'vitest';
import View from '../../views/ModelManagementView.vue';
import {fetchPlatformModels,savePlatformModel,apiRequest} from '../../services/api';
vi.mock('../../services/api',()=>({fetchPlatformModels:vi.fn(async()=>[]),savePlatformModel:vi.fn(async()=>({})),
  apiRequest:vi.fn(async()=>[{id:'tavily',name:'Tavily',enabled:true,configured:true,status:'NOT_TESTED'}]),
  deletePlatformModel:vi.fn(),publishPlatformModel:vi.fn(),setDefaultPlatformModel:vi.fn()}));

it('distinguishes a provider outage from an empty list and retries without losing the selection', async () => {
  const host = document.createElement('div');
  const app = createApp({render: () => h(View)});
  try {
    apiRequest.mockRejectedValueOnce(new Error('News Runtime HTTP 500'));
    const root = app.mount(host);
    await vi.waitFor(() => expect(root.$.subTree.component.proxy.providerListState).toBe('failed'));
    const view = root.$.subTree.component.proxy;
    view.openEdit({name:'A', type:'chat', internetSearchEnabled:true, searchProviderIds:['tavily']});
    await nextTick();
    expect(host.textContent).not.toContain('尚无可用检索引擎');
    expect(host.textContent).not.toContain('当前不可用');
    expect(host.textContent).not.toContain('HTTP 500');
    host.querySelector('.feature-alert button').click();
    await vi.waitFor(() => expect(host.querySelector('.search-engine-option input')?.checked).toBe(true));
    expect(host.textContent).not.toContain('暂时无法加载');
    apiRequest.mockResolvedValueOnce([]);
    await view.loadProviders();
    await nextTick();
    expect(host.textContent).toContain('尚无可用检索引擎');
  } finally {
    app.unmount();
  }
});

it('keeps the new model dialog open after backdrop clicks and save results until the user closes it', async () => {
  const host = document.createElement('div');
  const app = createApp({render: () => h(View)});
  try {
    const root = app.mount(host);
    await nextTick();
    const view = root.$.subTree.component.proxy;
    view.openCreate();
    view.form.name = 'draft-model';
    view.form.alias = 'Test draft';
    view.form.baseUrl = 'https://example.test/v1';
    view.form.apiKey = 'test-key';
    await nextTick();
    const dialog = () => host.querySelector('.model-dialog');
    const clickBackdrop = async () => {
      dialog().parentElement.click();
      await nextTick();
      expect(dialog()).not.toBeNull();
      expect(view.form.name).toBe('draft-model');
    };
    await clickBackdrop();

    savePlatformModel.mockRejectedValueOnce(new Error('Save failed'));
    await view.save();
    await nextTick();
    expect(dialog().querySelector('[role="alert"]').textContent).toBe('Save failed');
    expect(view.form.apiKey).toBe('test-key');

    await view.save();
    await nextTick();
    expect(dialog().querySelector('[role="status"]')).not.toBeNull();
    expect(view.form.alias).toBe('Test draft');
    expect(view.form.apiKey).toBe('');
    expect(dialog().querySelector('input[required]').readOnly).toBe(true);
    await clickBackdrop();

    dialog().querySelector('.feature-modal-header button').click();
    await nextTick();
    expect(dialog()).toBeNull();
  } finally {
    app.unmount();
    savePlatformModel.mockClear();
  }
});

describe('model request timeout form',()=>{
  it('paginates engines, locates saved entries and clamps the page after deletion', async () => {
    const host = document.createElement('div'), app = createApp({render: () => h(View)});
    let providers = Array.from({length: 4}, (_, index) => ({
      id: `engine-${index}`, name: `Engine ${index}`, kind: 'TAVILY',
      endpoint: `https://search.example.com/${index}`, enabled: true, configured: true,
    }));
    apiRequest.mockImplementation(async (path, options) => {
      if (options?.method === 'POST') return providers[3];
      if (options?.method === 'DELETE') { providers = providers.slice(0, 3); return {}; }
      return [...providers];
    });
    try {
      const root = app.mount(host); await nextTick();
      const view = root.$.subTree.component.proxy;
      view.openCreate(); await view.openProviderManager(); await nextTick();
      expect(host.querySelector('.search-engine-section-heading h3').textContent).toBe('联网搜索');
      expect(host.querySelector('.search-engine-section-heading button').textContent).toBe('维护检索引擎');
      expect(host.querySelectorAll('.search-engine-card')).toHaveLength(3);
      const pagination = () => host.querySelector('[aria-label="检索引擎分页"]');
      expect(pagination().textContent).toContain('1–3 / 4 条');
      pagination().querySelectorAll('button')[1].click(); await nextTick();
      expect(host.querySelectorAll('.search-engine-card')).toHaveLength(1);
      expect(host.querySelector('.search-engine-card').textContent).toContain('Engine 3');
      expect(pagination().querySelectorAll('button')[1].disabled).toBe(true);
      view.providerPage = 1;
      view.editProvider(providers[3]); await view.saveProvider(); await nextTick();
      expect(view.providerPage).toBe(2);
      view.pendingProviderDelete = providers[3]; await view.confirmProviderDelete(); await nextTick();
      expect(view.providerPage).toBe(1);
      expect(host.querySelectorAll('.search-engine-card')).toHaveLength(3);
      view.closeProviderManager(); await view.openProviderManager();
      expect(view.providerPage).toBe(1);
    } finally {
      app.unmount(); apiRequest.mockReset();
      apiRequest.mockResolvedValue([{id:'tavily',name:'Tavily',enabled:true,configured:true}]);
    }
  });
  it('maintains named engine endpoints with write-only keys and saves model choices independently',async()=>{
    const host=document.createElement('div'),app=createApp({render:()=>h(View)});
    try{
      const root=app.mount(host);await nextTick();const view=root.$.subTree.component.proxy;
      view.openEdit({name:'A',type:'chat',searchProviderIds:['first','second']});
      expect(view.form.searchProviderIds).toEqual(['first','second']);
      view.openEdit({name:'B',type:'chat',searchProviderIds:['second']});expect(view.form.searchProviderIds).toEqual(['second']);
      const provider={id:'custom',name:'Custom engine',endpoint:'https://search.example.com/search',kind:'TAVILY',enabled:true,configured:true};
      apiRequest.mockImplementation(async(path,options)=>options?.method==='POST'?provider:[provider]);
      await view.openProviderManager();view.editProvider(provider);
      expect(view.providerForm.apiKey).toBe('');expect(view.providerForm.endpoint).toBe(provider.endpoint);
      view.providerForm.apiKey='new-secret';await view.saveProvider();
      const write=apiRequest.mock.calls.findLast(([,options])=>options?.method==='POST');
      expect(JSON.parse(write[1].body)).toMatchObject({name:'Custom engine',endpoint:provider.endpoint,apiKey:'new-secret'});
      expect(view.providerForm.apiKey).toBe('');
      view.closeProviderManager();expect(view.providerForm.id).toBe('');
      view.openEdit({name:'A',type:'chat',internetSearchEnabled:true,searchProviderIds:['custom']});
      await view.save();expect(savePlatformModel.mock.calls.at(-1)[0]).toMatchObject({searchProviderIds:['custom'],internetSearchEnabled:true});
      view.openEdit({name:'A',type:'chat',internetSearchEnabled:true,searchProviderIds:[]});
      savePlatformModel.mockClear();await view.save();expect(savePlatformModel).not.toHaveBeenCalled();
    }finally{app.unmount();apiRequest.mockReset();apiRequest.mockResolvedValue([{id:'tavily',name:'Tavily',enabled:true,configured:true}]);savePlatformModel.mockClear();}
  });
  it('keeps Internet choices model-specific and saves the live off switch without Provider credentials',async()=>{
    const host=document.createElement('div');const app=createApp({render:()=>h(View)});
    try{const root=app.mount(host);await nextTick();const view=root.$.subTree.component.proxy;
      view.openEdit({name:'A',type:'chat',internetSearchEnabled:true,searchProviderId:'tavily'});
      expect(view.form.internetSearchEnabled).toBe(true);expect(view.form.searchProviderId).toBe('tavily');
      view.openEdit({name:'B',type:'chat'});expect(view.form.internetSearchEnabled).toBe(false);expect(view.form.searchProviderId).toBe('');
      view.openEdit({name:'A',type:'chat',internetSearchEnabled:true,searchProviderId:'tavily'});
      view.form.internetSearchEnabled=false;await view.save();
      expect(savePlatformModel.mock.calls.at(-1)[0]).toMatchObject({internetSearchEnabled:false,searchProviderId:'tavily'});
      expect(Object.keys(savePlatformModel.mock.calls.at(-1)[0])).not.toContain('searchApiKey');
    }finally{app.unmount();savePlatformModel.mockClear();}
  });
  it('shows and saves Agent Harness for each chat model and hides it for embedding models',async()=>{
    const host=document.createElement('div'),app=createApp({render:()=>h(View)});
    try{
      const root=app.mount(host);const view=root.$.subTree.component.proxy;
      const harness=()=>host.querySelector('select[name="codingEngine"]');
      view.openCreate();await nextTick();
      expect(harness().value).toBe('OPENCODE');
      view.form.name='new-chat';
      await view.save();
      expect(savePlatformModel.mock.calls.at(-1)[0]).toMatchObject({name:'new-chat',codingEngine:'OPENCODE'});
      view.openCreate();await nextTick();
      view.form.name='new-cline';
      harness().value='CLINE';harness().dispatchEvent(new Event('change'));
      await view.save();
      expect(savePlatformModel.mock.calls.at(-1)[0]).toMatchObject({name:'new-cline',codingEngine:'CLINE'});
      view.openEdit({name:'legacy',type:'chat',codingEngine:null});await nextTick();
      expect(harness().labels[0].textContent).toContain('Agent Harness');
      expect([...harness().options].map(option=>[option.value,option.textContent])).toEqual([['OPENCODE','default'],['CLINE','cline']]);
      expect(harness().value).toBe('CLINE');
      harness().value='OPENCODE';harness().dispatchEvent(new Event('change'));
      await view.save();expect(savePlatformModel.mock.calls.at(-1)[0]).toMatchObject({name:'legacy',codingEngine:'OPENCODE'});
      view.openEdit({name:'saved',type:'chat',codingEngine:'OPENCODE'});await nextTick();
      expect(harness().value).toBe('OPENCODE');
      view.openEdit({name:'embedding',type:'embedding'});await nextTick();
      expect(harness()).toBeNull();
    }finally{app.unmount();savePlatformModel.mockClear();}
  });
  it('defaults maximum output to 4096 for both engines and preserves valid saved limits',async()=>{
    const host=document.createElement('div'),app=createApp({render:()=>h(View)});
    try{
      const root=app.mount(host);const view=root.$.subTree.component.proxy;
      view.openCreate();
      expect(view.form.maxTokens).toBe(4096);
      expect(view.form.contextWindowTokens).toBe(32768);
      expect(view.tokenPreset).toBe("low");
      for(const codingEngine of ['CLINE','OPENCODE']){
        view.openEdit({name:'test',type:'chat',codingEngine,maxTokens:null});
        expect(view.form.maxTokens).toBe(4096);
        view.form.maxTokens='';
        await view.save();
        expect(savePlatformModel.mock.calls.at(-1)[0]).toMatchObject({codingEngine,maxTokens:4096});
      }
      view.openEdit({name:'legacy',type:'chat',codingEngine:'CLINE',maxTokens:-1});await nextTick();
      expect(view.form.maxTokens).toBe(-1);
      const harness=host.querySelector('select[name="codingEngine"]');
      harness.value='OPENCODE';harness.dispatchEvent(new Event('change'));
      expect(view.form.maxTokens).toBe(4096);
      view.openEdit({name:'configured',type:'chat',codingEngine:'OPENCODE',maxTokens:8192});
      expect(view.form.maxTokens).toBe(8192);
      view.openEdit({name:'configured',type:'chat',codingEngine:'OPENCODE',
        contextWindowTokens:120000,maxTokens:8192});
      await nextTick();
      expect(view.form.contextWindowTokens).toBe(120000);
      const preset=host.querySelector('select[name="tokenPreset"]');
      preset.value='high';
      preset.dispatchEvent(new Event('change'));
      expect(view.form.contextWindowTokens).toBe(131072);
      expect(view.form.maxTokens).toBe(8192);
      [...host.querySelectorAll('button')].find(button => button.textContent === '同步 Token 初始值').click();
      expect(view.form.maxTokens).toBe(4096);
      await view.save();
      expect(savePlatformModel.mock.calls.at(-1)[0]).toMatchObject({contextWindowTokens:131072,maxTokens:4096});
    }finally{app.unmount();savePlatformModel.mockClear();}
  });
  it('defaults to 300 seconds, reloads per-model values, rejects invalid input and saves seconds',async()=>{
    const host=document.createElement('div');const app=createApp({render:()=>h(View)});
    try {
      const root=app.mount(host);await nextTick();const view=root.$.subTree.component.proxy;
      view.openCreate();await nextTick();
      const input=host.querySelector('input[type="number"][max="20"]');
      expect(input.value).toBe('5');expect(host.textContent).toContain('模型请求总时限（分钟）');
      view.openEdit({name:'A',type:'chat',requestTimeoutSeconds:120});expect(view.form.requestTimeoutSeconds).toBe(120);
      view.openEdit({name:'B',type:'chat',requestTimeoutSeconds:600});expect(view.form.requestTimeoutSeconds).toBe(600);
      for(const invalid of [0,-2,1.5,1201]) {
        view.form.requestTimeoutSeconds=invalid;await view.save();expect(view.error).toBe(true);
      }
      expect(savePlatformModel).not.toHaveBeenCalled();
      view.form.requestTimeoutSeconds=600;await view.save();expect(savePlatformModel.mock.calls[0][0].requestTimeoutSeconds).toBe(600);
      view.openEdit({name:'legacy',type:'chat'});expect(view.form.requestTimeoutSeconds).toBe(300);
      expect(fetchPlatformModels).toHaveBeenCalled();
    } finally {app.unmount();}
  });
});

it('presets three reasoning levels, saves manual mappings, and can disable a published preference',async()=>{
  const host=document.createElement('div'),app=createApp({render:()=>h(View)});
  try{
    const root=app.mount(host);
    const view=root.$.subTree.component.proxy;
    view.openCreate();
    await nextTick();
    const checkbox=[...host.querySelectorAll('label.model-checkbox')].find(label=>label.textContent.includes('\u542f\u7528\u601d\u8003\u5f3a\u5ea6')).querySelector('input');
    expect(checkbox.checked).toBe(true);
    expect(checkbox.closest('.model-form-section').querySelector('h3').textContent).toBe('思考强度');
    expect(view.form.codingReasoning.levels).toEqual({low:'low',medium:'medium',xhigh:'xhigh'});
    const format=host.querySelector('.model-reasoning-grid select');
    expect([...format.options].map(option=>option.textContent)).toEqual(['OpenAI / 兼容接口','DeepSeek V4','Qwen','腾讯混元 Hy3']);
    expect([...host.querySelectorAll('.model-reasoning-grid label:not(.model-field-wide) span')].map(label=>label.textContent))
      .toEqual(['低 (low)','中 (medium)','极高 (xhigh)','极简 (minimal)','高 (high)']);
    format.value='hunyuan-template';
    format.dispatchEvent(new Event('change'));
    await nextTick();
    expect(view.form.codingReasoning.levels).toEqual({low:'low',medium:'high'});
    view.form.codingReasoning.levels.low=undefined;
    await view.save();
    expect(savePlatformModel.mock.calls.at(-1)[0].codingReasoning).toEqual({enabled:true,parameter:'hunyuan-template',levels:{medium:'high'}});
    view.openEdit({name:'hy',type:'chat',codingReasoning:{enabled:true,parameter:'hunyuan-template',levels:{medium:'high'}}});
    view.setReasoningEnabled(false);
    await view.save();
    expect(savePlatformModel.mock.calls.at(-1)[0].codingReasoning).toEqual({enabled:false});
    view.openEdit({name:'hy',type:'chat',codingReasoning:{enabled:false}});
    await nextTick();
    expect(host.querySelector('.model-reasoning-grid')).toBeNull();
    expect(view.form.codingReasoning.enabled).toBe(false);
    view.openEdit({name:'legacy',type:'chat',codingReasoning:null});
    expect(view.form.codingReasoning.levels).toEqual({low:'low',medium:'medium',xhigh:'xhigh'});
    view.form.baseUrl='https://dashscope.example/api/v1/services/aigc/text-generation/generation';
    await nextTick();
    expect(host.querySelector('.model-reasoning-grid')).toBeNull();
    await view.save();
    expect(savePlatformModel.mock.calls.at(-1)[0].codingReasoning).toBeNull();
  }finally{app.unmount();savePlatformModel.mockClear();}
});
