// @vitest-environment jsdom
import { createApp, h, nextTick, reactive } from "vue";
import { it, expect, afterEach, beforeEach, vi } from "vitest";
import PromptComposer from "./PromptComposer.vue";
import {setWorkspaceContext} from '../js/utils/workspaceContext';
let app, host;
const settleIdeas=async()=>{for(let i=0;i<6;i++)await nextTick();};
it("turns an @ lookup into a structured business selection without sending the mention token", async () => {
 const fetch = vi.spyOn(globalThis, "fetch").mockImplementation(async () => new Response(JSON.stringify({
   code: 200, data: { skills: [{ id: "reconcile", name: "核对技能" }], page: 0, totalPages: 1 },
 }), { headers: { "Content-Type": "application/json" } }));
 const send = vi.fn();
 host = document.createElement("div");
 app = createApp({ render: () => h(PromptComposer, { businessReferencesEnabled: true, selectedAgentId: "a", onSend: send }) });
 try {
   app.mount(host);
   const editor = host.querySelector("textarea");
   editor.value = "核对订单 @核对";
   editor.setSelectionRange(editor.value.length, editor.value.length);
   editor.dispatchEvent(new Event("input", { bubbles: true }));
   await vi.waitFor(() => expect(host.querySelector(".business-reference-picker li button")).not.toBeNull());
   editor.dispatchEvent(new KeyboardEvent("keydown", { key: "Enter", bubbles: true, cancelable: true }));
   await nextTick();
   expect(send).not.toHaveBeenCalled();
   expect(editor.value).toBe("核对订单 ");
   expect(host.querySelector('[aria-label="移除 核对技能"]')).not.toBeNull();
   host.querySelector("form").dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
   expect(send).toHaveBeenCalledWith(expect.objectContaining({
     query: "核对订单 ", businessReferences: { skills: ["reconcile"], documents: [] },
   }));
 } finally { fetch.mockRestore(); }
});
it("picks an authorized document using the document search endpoint", async () => {
  const fetch = vi.spyOn(globalThis, "fetch").mockImplementation(async url => new Response(JSON.stringify({
    code: 200, data: url.includes("/search?")
      ? { results: [{ docId: "doc-1", title: "运营手册" }], page: 1, totalPages: 1 }
      : { skills: [], page: 0, totalPages: 0 },
  })));
  const send = vi.fn();
  host = document.createElement("div");
  app = createApp({ render: () => h(PromptComposer, { businessReferencesEnabled: true, selectedAgentId: "a", onSend: send }) });
  try {
    app.mount(host);
    const editor = host.querySelector("textarea");
    editor.value = "核对订单 @";
    editor.setSelectionRange(editor.value.length, editor.value.length);
    editor.dispatchEvent(new Event("input", { bubbles: true }));
    await nextTick();
    [...host.querySelectorAll(".business-reference-tabs button")].find(button => button.textContent === "文档").click();
    await vi.waitFor(() => expect(host.querySelector(".business-reference-picker strong")?.textContent).toBe("运营手册"));
    expect(fetch.mock.calls.some(([url]) => url.startsWith("/api/v1/search?") && new URLSearchParams(url.split("?")[1]).get("page") === "1")).toBe(true);
    host.querySelector(".business-reference-picker li button").click();
    await nextTick();
    host.querySelector("form").dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
    expect(send).toHaveBeenCalledWith(expect.objectContaining({
      query: "核对订单 ", businessReferences: { skills: [], documents: ["doc-1"] },
    }));
  } finally { fetch.mockRestore(); }
});
it('passes explicit resource use only for this submission and resets the choice',async()=>{
 const send=vi.fn();host=document.createElement('div');
 app=createApp({render:()=>h(PromptComposer,{agentRequired:true,selectedAgentId:'a',agents:[{id:'a',name:'Research',marketStatus:'published'}],modelValue:'Compare prices and news',onSend:send})});
 app.mount(host);await nextTick();
 const label=[...host.querySelectorAll('label')].find(el=>el.textContent.includes('本次明确使用已授权资料'));
 expect(label).toBeTruthy();const input=label.querySelector('input');input.checked=true;input.dispatchEvent(new Event('change',{bubbles:true}));await nextTick();
 host.querySelector('form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));await nextTick();
 expect(send).toHaveBeenLastCalledWith(expect.objectContaining({resourceExplorationApproved:true}));expect(input.checked).toBe(false);
 host.querySelector('form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));await nextTick();
 expect(send).toHaveBeenLastCalledWith(expect.objectContaining({resourceExplorationApproved:false}));
});
it.each([false,true])('shows pending and completed request states with a spinner (compact=%s)',async compact=>{
 let finish;const provider=vi.fn(()=>new Promise(resolve=>{finish=resolve;}));
 host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{compact,showIdea:true,ideaProvider:provider})});app.mount(host);
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();
 expect(provider).toHaveBeenCalledTimes(1);expect(host.querySelector('.composer-ideas').getAttribute('aria-busy')).toBe('true');
 expect(host.querySelector('.composer-ideas').dataset.requestState).toBe('pending');
 expect(host.querySelectorAll('.composer-idea-spinner')).toHaveLength(2);
 expect(host.querySelector('[aria-label="提问灵感"]').textContent).toContain('思考中');
 finish({ideas:[{title:'核对范围',prompt:'请核对范围'}]});await settleIdeas();
 expect(host.querySelectorAll('.composer-idea-spinner')).toHaveLength(0);
 expect(host.querySelector('.composer-ideas').dataset.requestState).toBe('succeeded');
 expect(host.querySelector('[role=status]').textContent).toContain('已生成 1 条建议');
 expect(host.querySelector('[aria-label="提问灵感"]').textContent).toContain('灵感');
});
it('reopens the same pending and completed suggestions and generates again only on refresh', async () => {
 let finish;
 const provider=vi.fn().mockImplementationOnce(()=>new Promise(resolve=>{finish=resolve;}))
   .mockResolvedValueOnce({ideas:[{title:'新建议',prompt:'查看新结果'}]});
 host=document.createElement('div');
 app=createApp({render:()=>h(PromptComposer,{showIdea:true,ideaProvider:provider})});app.mount(host);
 const toggle=host.querySelector('[aria-label="提问灵感"]');
 toggle.click();await settleIdeas();
 host.querySelector('[aria-label="关闭提问建议"]').click();await settleIdeas();
 expect(host.querySelector('.composer-ideas')).toBeNull();
 expect(provider.mock.calls[0][0].signal.aborted).toBe(false);
 toggle.click();await settleIdeas();
 expect(provider).toHaveBeenCalledTimes(1);
 expect(host.querySelector('.composer-ideas').dataset.requestState).toBe('pending');
 toggle.click();await settleIdeas();
 finish({ideas:[{title:'初次建议',prompt:'查看初次结果'}]});await settleIdeas();
 toggle.click();await settleIdeas();
 expect(host.querySelector('.composer-idea-option').textContent).toContain('初次建议');
 expect(provider).toHaveBeenCalledTimes(1);
 host.querySelector('.composer-idea-refresh').click();await settleIdeas();
 expect(provider).toHaveBeenCalledTimes(2);
 expect(host.querySelector('.composer-idea-option').textContent).toContain('新建议');
});
it('can append a model question to long pasted chat material without discarding the original',async()=>{
 const original='补充日志\n'+('09:30 华东区登录超时\n'.repeat(700));
 host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{showIdea:true,modelValue:original,maxLength:200000,ideaProvider:async()=>({ideas:[{title:'确认范围',prompt:'请确认华东区故障的影响范围。'}]})})});app.mount(host);
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();host.querySelector('.composer-idea-option').click();await settleIdeas();
 expect(host.querySelector('textarea').value).toBe(original+'\n\n分析问题：\n请确认华东区故障的影响范围。');expect(host.querySelector('.composer-idea-error')).toBeNull();
});
it('shows one yellow idea button in the normal chat toolbar and never submits a selected suggestion',async()=>{
 const send=vi.fn();host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{showIdea:true,showSuggestions:false,modelValue:'登录故障',ideaProvider:async()=>({ideas:[{title:'确认影响范围',prompt:'请确认哪些用户出现登录故障及起始时间。'}]}),onSend:send})});app.mount(host);
 expect(host.querySelectorAll('[aria-label="提问灵感"]')).toHaveLength(1);expect(host.querySelector('.composer-toolbar [aria-label="提问灵感"]')).not.toBeNull();
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();host.querySelector('.composer-idea-option').click();await settleIdeas();
 expect(host.querySelector('textarea').value).toContain('登录故障');expect(host.querySelector('textarea').value).toContain('起始时间');expect(send).not.toHaveBeenCalled();
});
it('keeps pasted source text intact when the model suggests a differently worded question',async()=>{
 const original='  date,assets\n2026-07-31,12200\n原始补充口径\n';
 host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{compact:true,showIdea:true,modelValue:original,ideaProvider:async()=>({ideas:[{title:'核对资产',prompt:'请核对期末资产与净流入之间的差异。'}]})})});app.mount(host);
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();host.querySelector('.composer-idea-option').click();await settleIdeas();
 expect(host.querySelector('textarea').value).toBe(original+'\n\n分析问题：\n请核对期末资产与净流入之间的差异。');
});
it('generates suggestions asynchronously and ignores results after the draft changes',async()=>{
 let finish;const provider=vi.fn(()=>new Promise(resolve=>{finish=resolve;}));
 const props=reactive({compact:true,showIdea:true,modelValue:'当前盈亏差异',selectedAgentId:'authorized',ideaProvider:provider});
 host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,props)});app.mount(host);
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();
 expect(host.querySelector('[role=status]').textContent).toContain('正在');expect(host.querySelector('.composer-idea-option')).toBeNull();expect(provider).toHaveBeenCalledWith(expect.objectContaining({draft:'当前盈亏差异',agentId:'authorized',signal:expect.any(AbortSignal)}));
 const signal=provider.mock.calls[0][0].signal;expect(signal.aborted).toBe(false);
 props.modelValue='补充新的期间';await settleIdeas();finish({ideas:[{title:'过期建议',prompt:'不应显示'}]});await settleIdeas();
 expect(signal.aborted).toBe(true);
 expect(host.querySelector('[aria-label="提问建议"]')).toBeNull();expect(host.querySelector('textarea').value).toBe('补充新的期间');
});
it('ends a stalled model request with a retry action and starts a fresh request on retry',async()=>{
 vi.useFakeTimers();
 try{
  const provider=vi.fn().mockImplementationOnce(()=>new Promise(()=>{})).mockResolvedValueOnce({ideas:[{title:'确认范围',prompt:'确认本期业务范围'}]});
  host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{showIdea:true,ideaProvider:provider})});app.mount(host);
  host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();
  expect(provider).toHaveBeenCalledTimes(1);expect(host.querySelector('[role=status]').textContent).toContain('已请求模型');
  await vi.advanceTimersByTimeAsync(50000);await settleIdeas();
  expect(provider.mock.calls[0][0].signal.aborted).toBe(true);expect(host.querySelector('[role=status]')).toBeNull();
  expect(host.querySelector('[role=alert]').textContent).toContain('超时');
  host.querySelector('.composer-idea-refresh').click();await settleIdeas();
  expect(provider).toHaveBeenCalledTimes(2);expect(provider.mock.calls[1][0].signal.aborted).toBe(false);expect(host.querySelector('.composer-idea-option').textContent).toContain('确认范围');
 }finally{vi.useRealTimers();}
});
it('shows generation failures without fabricated fallback suggestions and can retry',async()=>{
 const provider=vi.fn().mockRejectedValueOnce(new Error('模型暂不可用')).mockResolvedValueOnce({ideas:[{title:'核对资金变动',prompt:'结合补充资料核对期末资产与净流入的差异'}]});
 host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{compact:true,showIdea:true,ideaProvider:provider})});app.mount(host);
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();expect(host.querySelector('[role=alert]').textContent).toContain('模型暂不可用');expect(host.querySelector('.composer-idea-option')).toBeNull();
 host.querySelector('.composer-idea-refresh').click();await settleIdeas();expect(provider).toHaveBeenCalledTimes(2);expect(host.querySelector('.composer-idea-option').textContent).toContain('核对资金变动');
});
beforeEach(()=>{const storage=new Map();vi.stubGlobal('localStorage',{getItem:key=>storage.get(key)??null,setItem:(key,value)=>storage.set(key,String(value)),clear:()=>storage.clear()});});
afterEach(() => {
  app?.unmount();
  host?.remove();
  setWorkspaceContext(null);localStorage.clear();
  vi.unstubAllGlobals();
});
it('persists adaptive layout preferences in the existing user/workspace scope and sends a snapshot',async()=>{
  const scope={tenantId:'tenant',userId:'owner',workspaceId:'zhice'};setWorkspaceContext(scope);
  host=document.createElement('div');document.body.append(host);const sends=[];
  const mount=()=>{app=createApp({render:()=>h(PromptComposer,{modelValue:'Analyze data',onSend:value=>sends.push(value)})});app.mount(host);};
  mount();host.querySelector('[role=switch]').click();await nextTick();
  const strategy=host.querySelector('[aria-label="报告排版策略"]');expect(strategy.value).toBe('auto');
  strategy.value='concise';strategy.dispatchEvent(new Event('change',{bubbles:true}));await nextTick();
  const profile=host.querySelector('[aria-label="图形场景与配色"]');expect(profile.value).toBe('financial-auto');
  profile.value='financial-cn';profile.dispatchEvent(new Event('change',{bubbles:true}));await nextTick();
  host.querySelector('form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));await nextTick();
  expect(sends[0].reportPresentation).toMatchObject({strategy:'concise',autoCharts:true,autoImages:true,styleProfile:'financial-cn'});
  app.unmount();mount();host.querySelector('[role=switch]').click();await nextTick();
  expect(host.querySelector('[aria-label="报告排版策略"]').value).toBe('concise');
  expect(host.querySelector('[aria-label="图形场景与配色"]').value).toBe('financial-cn');
  app.unmount();setWorkspaceContext({...scope,userId:'another-owner'});mount();host.querySelector('[role=switch]').click();await nextTick();
  expect(host.querySelector('[aria-label="报告排版策略"]').value).toBe('auto');
});
it('opens chart scenes outside the compact composer and sends only the selected style override',async()=>{
  const scope={tenantId:'tenant',userId:'owner',workspaceId:'data-exploration'};
  const sends=[];
  host=document.createElement('div');document.body.append(host);
  const mount=()=>{app=createApp({render:()=>h(PromptComposer,{
    compact:true,modelValue:'Analyze data',workspaceContext:scope,inheritedStyleProfile:'financial-international',
    onSend:value=>sends.push(value),
  })});app.mount(host);};
  const picker=()=>host.querySelector('button[aria-label^="图形场景"]');
  const submit=()=>host.querySelector('form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));
  mount();await nextTick();
  expect(picker().textContent).toContain('绿涨红跌');
  submit();expect(sends.at(-1)).not.toHaveProperty('reportPresentation');
  picker().click();await nextTick();
  const list=document.getElementById(picker().getAttribute('aria-controls'));
  expect(host.contains(list)).toBe(false);
  expect(list.querySelector('[aria-selected=true]').textContent).toBe('金融分析 · 绿涨红跌');
  [...list.querySelectorAll('[role=option]')].find(option=>option.textContent==='金融分析 · 红涨绿跌').click();
  await nextTick();submit();
  expect(sends.at(-1).reportPresentation).toEqual({styleProfile:'financial-cn'});
  app.unmount();mount();await nextTick();
  expect(picker().textContent).toContain('红涨绿跌');
});
it("defaults business conversations to plain answers and keeps the user's report choice", async () => {
  host = document.createElement("div");
  document.body.append(host);
  const sends = [],
    props = reactive({ modelValue: "Analyze this dataset", conversationKey: "one", businessReferencesEnabled: true });
  app = createApp({
    render: () => h(PromptComposer, { ...props, onSend: (value) => sends.push(value) }),
  });
  app.mount(host);
  await nextTick();
  const toggle = host.querySelector("[role=switch]");
  expect(toggle.textContent).toContain("图文报告");
  expect(toggle.getAttribute("aria-checked")).toBe("false");
  expect(host.querySelector(".report-layout-settings")).toBeNull();
  host.querySelector("form").dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  expect(sends[0]).toMatchObject({ reportMode: "off", documentWorkflow: false });
  expect(sends[0]).not.toHaveProperty("reportPresentation");
  toggle.click();
  await nextTick();
  const format = host.querySelector('[aria-label="图表输出"]');
  format.value = "HTML_PNG";
  format.dispatchEvent(new Event("change"));
  host
    .querySelector("form")
    .dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await nextTick();
  expect(sends[1]).toMatchObject({ reportMode: "visual", reportPresentation: { chartOutputMode: "HTML_PNG" } });
  expect(toggle.getAttribute("aria-checked")).toBe("true");
  expect(sends[1].documentWorkflow).toBe(false);
  expect(sends[1]).not.toHaveProperty("webSearch");
  props.conversationKey = "two";
  await nextTick();
  host
    .querySelector("form")
    .dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await nextTick();
  expect(sends[2]).toMatchObject({ reportMode: "visual", reportPresentation: { chartOutputMode: "HTML_PNG" } });
  toggle.click();
  await nextTick();
  expect(toggle.getAttribute("aria-checked")).toBe("false");
  expect(toggle.classList.contains("active")).toBe(false);
  host
    .querySelector("form")
    .dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await nextTick();
  expect(sends[3].reportMode).toBe("off");
  expect(sends[3]).not.toHaveProperty("reportPresentation");
});

it("preserves the selection during execution alongside the document workflow badge", async () => {
  host = document.createElement("div");
  document.body.append(host);
  const sends = [];
  const props = reactive({
    modelValue: "Analyze documents",
    loading: false,
    selectedAgentId: "document-agent",
    agents: [
      {
        id: "document-agent",
        name: "Document agent",
        marketStatus: "published",
        boundDocumentCount: 1,
      },
    ],
  });
  app = createApp({
    render: () => h(PromptComposer, { ...props, onSend: (value) => sends.push(value) }),
  });
  app.mount(host);
  await nextTick();
  const toggle = host.querySelector('[role="switch"]');
  expect(host.querySelector(".workflow-badge").textContent.trim()).toBe("文档工作流");
  toggle.click();
  await nextTick();
  props.loading = true;
  await nextTick();
  expect(toggle.disabled).toBe(true);
  toggle.click();
  host
    .querySelector("form")
    .dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await nextTick();
  expect(sends).toHaveLength(0);
  expect(toggle.getAttribute("aria-checked")).toBe("true");
  props.loading = false;
  await nextTick();
  host
    .querySelector("form")
    .dispatchEvent(new Event("submit", { bubbles: true, cancelable: true }));
  await nextTick();
  expect(sends[0]).toMatchObject({ reportMode: "visual", documentWorkflow: true });
  props.loading = true;
  props.runningVisualReport = sends[0].reportMode === "visual";
  await nextTick();
  expect(toggle.disabled).toBe(true);
  expect(toggle.getAttribute("aria-checked")).toBe("true");
  expect(toggle.classList.contains("active")).toBe(true);
  expect(toggle.textContent).toContain("已启用");
  props.loading = false;
  props.runningVisualReport = false;
  await nextTick();
  expect(toggle.getAttribute("aria-checked")).toBe("true");
  toggle.click();
  await nextTick();
  expect(toggle.getAttribute("aria-checked")).toBe("false");
});

it('uses compact input with inherited-data disabling while preserving send behavior',async()=>{
 const props=reactive({compact:true,inputDisabled:true,modelValue:'继续分析',placeholder:'继续提问'}),sends=[];host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{...props,onSend:v=>sends.push(v)})});app.mount(host);await nextTick();expect(host.querySelector('[role=switch]')).toBeNull();expect(host.querySelector('textarea').disabled).toBe(true);host.querySelector('form').dispatchEvent(new Event('submit',{cancelable:true}));expect(sends).toHaveLength(0);props.inputDisabled=false;await nextTick();host.querySelector('form').dispatchEvent(new Event('submit',{cancelable:true}));expect(sends[0].query).toBe('继续分析');
});

it('puts Agent selection below the input and only fills an editable draft when an idea is picked',async()=>{
 const props=reactive({compact:true,showAgentPicker:true,showIdea:true,agentRequired:true,modelValue:'核对本期交易',ideaProvider:async()=>({ideas:[{title:'核对交易',prompt:'核对本期交易并明确比较基准'}]}),agents:[],ideaContext:{hasResult:true,title:'客户资产'}}),sends=[];
 host=document.createElement('div');document.body.append(host);app=createApp({render:()=>h(PromptComposer,{...props,onSend:v=>sends.push(v)})});app.mount(host);await nextTick();
 expect(host.querySelector('form [aria-label="选择 Agent"]')).toBeNull();expect(host.querySelector('.composer-agent-footer select')).not.toBeNull();
 expect(host.querySelector('textarea').disabled).toBe(false);expect(host.querySelector('[type=submit]').disabled).toBe(true);
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();expect(host.querySelector('[aria-label="提问建议"]')).not.toBeNull();
 host.querySelector('.composer-idea-option').click();await nextTick();expect(host.querySelector('textarea').value).toContain('核对本期交易');expect(host.querySelector('textarea').value).toContain('比较基准');
 expect(sends).toHaveLength(0);expect(host.querySelector('[aria-label="提问建议"]')).toBeNull();
});
it('closes stale ideas when the analysis changes and never truncates an overlong draft',async()=>{
 const props=reactive({compact:true,showIdea:true,modelValue:'原问题',ideaProvider:async()=>({ideas:[{title:'细化问题',prompt:'原问题与比较基准及其变动原因'}]}),maxLength:5,ideaContext:{title:'原分析'}});
 host=document.createElement('div');document.body.append(host);app=createApp({render:()=>h(PromptComposer,props)});app.mount(host);await nextTick();
 host.querySelector('[aria-label="提问灵感"]').click();await settleIdeas();host.querySelector('.composer-idea-option').click();await nextTick();
 expect(host.querySelector('textarea').value).toBe('原问题');expect(host.querySelector('[role=alert]').textContent).toContain('超过');
 props.ideaContext={title:'新分析'};await nextTick();expect(host.querySelector('[aria-label="提问建议"]')).toBeNull();
});
it('keeps sending disabled for a stale Agent id while allowing question drafting and ideas',async()=>{
 const sends=[];host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{compact:true,showIdea:true,agentRequired:true,selectedAgentId:'revoked',agents:[{id:'available',name:'已发布',marketStatus:'published'}],modelValue:'我的问题',onSend:v=>sends.push(v)})});app.mount(host);await nextTick();
 expect(host.querySelector('textarea').disabled).toBe(false);expect(host.querySelector('[aria-label="提问灵感"]').disabled).toBe(false);expect(host.querySelector('[type=submit]').disabled).toBe(true);
 host.querySelector('form').dispatchEvent(new Event('submit',{bubbles:true,cancelable:true}));expect(sends).toHaveLength(0);
});

it('offers only published agents in compact mode and requires a selection before sending',async()=>{const props=reactive({compact:true,showAgentPicker:true,agentRequired:true,modelValue:'分析资产',selectedAgentId:'',agents:[{id:'a',name:'业务分析',marketStatus:'published'},{id:'b',name:'未发布',marketStatus:'draft'}]}),sends=[],changes=[];host=document.createElement('div');app=createApp({render:()=>h(PromptComposer,{...props,onSend:v=>sends.push(v),'onUpdate:selectedAgentId':v=>changes.push(v)})});app.mount(host);await nextTick();const picker=host.querySelector('[aria-label="选择 Agent"]');expect([...picker.options].map(o=>o.value)).toEqual(['','a']);expect(host.querySelector('[type=submit]').disabled).toBe(true);picker.value='a';picker.dispatchEvent(new Event('change'));expect(changes).toEqual(['a']);props.selectedAgentId='a';await nextTick();host.querySelector('form').dispatchEvent(new Event('submit',{cancelable:true}));expect(sends[0].agentId).toBe('a');expect(host.querySelector('[role=switch]')).toBeNull();});

it('follows the model by default, remembers the choice, and emits only model-supported reasoning',async()=>{
 const props=reactive({modelValue:'Analyze results',reasoningEfforts:['minimal','low','medium','high','xhigh'],
  workspaceContext:{tenantId:'reasoning-fixture',userId:'owner',workspaceId:'chat'}});
 const sent=[];
 host=document.createElement('div');
 const mount=()=>{app=createApp({render:()=>h(PromptComposer,{...props,onSend:payload=>sent.push(payload)})});app.mount(host);};
 const label='\u601d\u8003\u5f3a\u5ea6';
 const picker=()=>host.querySelector('button[role="combobox"]');
 const menu=()=>document.getElementById(picker().getAttribute('aria-controls'));
 const send=()=>host.querySelector('form').dispatchEvent(new Event('submit',{cancelable:true}));
 mount();await nextTick();
 const toolbar=host.querySelector('.composer-toolbar');
 expect(toolbar.contains(picker())).toBe(true);
 expect([...toolbar.querySelectorAll('select, button[role]')].map(el=>el.getAttribute('aria-label')))
   .toEqual(['\u9009\u62e9 Agent',label+'，跟随模型','\u56fe\u6587\u62a5\u544a']);
 expect(host.querySelector('.composer-idea-control')).toBeNull();
 picker().click();await nextTick();
 expect([...menu().querySelectorAll('[role="option"]')].map(option=>option.textContent)).toEqual(['跟随模型','极简','低','中','高','极高','关闭']);
 expect(menu().querySelector('[aria-selected="true"]').textContent).toBe('跟随模型');
 const visibleEffort=()=>picker().querySelector('.toolbar-option-value').textContent;
 expect(visibleEffort()).toBe('跟随模型');
 send();
 picker().dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}));
 picker().dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}));
 picker().dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}));
 picker().dispatchEvent(new KeyboardEvent('keydown',{key:'ArrowDown',bubbles:true}));
 picker().dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true}));await nextTick();
 expect(visibleEffort()).toBe('高');
 send();expect(sent.map(x=>x.codingReasoningEffort)).toEqual([undefined,'high']);
 app.unmount();mount();await nextTick();expect(visibleEffort()).toBe('高');
 picker().dispatchEvent(new KeyboardEvent('keydown',{key:'Home',bubbles:true}));await nextTick();
 menu().querySelector('[aria-selected="true"]').dispatchEvent(new Event('pointerenter'));
 picker().dispatchEvent(new KeyboardEvent('keydown',{key:'Enter',bubbles:true}));await nextTick();
 expect(visibleEffort()).toBe('跟随模型');
 send();expect(sent.at(-1)).not.toHaveProperty('codingReasoningEffort');
 picker().click();await nextTick();
 menu().querySelectorAll('[role="option"]')[4].click();await nextTick();
 send();expect(sent.at(-1).codingReasoningEffort).toBe('high');
 props.reasoningEfforts=['low'];await nextTick();send();
 expect(sent.at(-1)).not.toHaveProperty('codingReasoningEffort');
 props.compact=true;await nextTick();
 expect(host.querySelector('.composer-idea-control').contains(picker())).toBe(true);
 expect(visibleEffort()).toBe('跟随模型');
 picker().click();await nextTick();
 menu().querySelectorAll('[role="option"]')[2].click();await nextTick();send();
 expect(sent.at(-1).codingReasoningEffort).toBe('off');
 props.reasoningEfforts=[];await nextTick();expect(picker().disabled).toBe(true);send();
 expect(visibleEffort()).toBe('不可用');
 expect(sent.at(-1)).not.toHaveProperty('codingReasoningEffort');
});

it("shows a spinner until a task can stop and never sends while busy", async () => {
  const props = reactive({ loading: true, stopAvailable: false, modelValue: "question",
    busyLabel: "正在准备任务" });
  const onSend = vi.fn(), onStop = vi.fn();
  host = document.createElement("div");
  app = createApp({ render: () => h(PromptComposer, { ...props, onStop, onSend }) });
  document.body.append(host);
  app.mount(host);
  try {
    const button = host.querySelector(".send-button");
    expect(button.disabled).toBe(true);
    expect(button.title).toBe("正在准备任务");
    expect(button.querySelector(".composer-idea-spinner")).not.toBeNull();
    expect(button.querySelectorAll("svg")).toHaveLength(1);
    props.stopAvailable = true;
    await nextTick();
    expect(button.disabled).toBe(false);
    expect(button.classList.contains("stopping")).toBe(true);
    expect(button.title).toBe("停止当前任务");
    expect(button.querySelectorAll("svg")).toHaveLength(2);
    button.click();
    expect(onStop).toHaveBeenCalledOnce();
    props.stopAvailable = false;
    props.busyLabel = "正在停止任务";
    await nextTick();
    expect(button.title).toBe("正在停止任务");
    expect(button.disabled).toBe(true);
    expect(onSend).not.toHaveBeenCalled();
    props.loading = false;
    await nextTick();
    expect(button.title).toBe("发送问题");
    expect(button.querySelector(".composer-run-indicator")).toBeNull();
  } finally { app.unmount(); host.remove(); }
});
