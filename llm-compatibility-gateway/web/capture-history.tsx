import React,{useEffect,useState} from 'react';
import {Alert,Button,Card,DatePicker,Form,Radio,InputNumber,Input,Modal,Popconfirm,Switch,Select,Space,Table,Tabs,Tag,Typography} from 'antd';
import type {Policy as StoredPolicy} from '../server/history.js';
import type {Config,Model} from '../server/config.js';
import type {RecordView,diagnoseRecord} from '../server/replay-package.js';
import type {Protocol} from '../protocol/compat-schema.js';

type Report=ReturnType<typeof diagnoseRecord>;
type Entry={client:string;pin:number;reason?:string;debug:number;principal?:string;task?:string;attempt?:string;requestId?:string;id:string;time:number;model:string;status:number;session?:string;outcome:string;limited:number};
type Storage={partial:number;compressed:number;paused:boolean;used:number;count:number;oldest:number;free:number;reserve:number;sessions:number;errors:number;
  lastClean:number;lost:number;queued:number;peak:number;failures:{time:number;id:string;reason:string}[]};
type Listing={storage:Storage;rows:Entry[];page:number;total:number;exportable:boolean;clients:{value:string;label:string;bound:boolean}[];principals:{value:string;label:string}[];policy:Policy;audit:unknown[]};
type Filters={client?:string;task?:string;model?:string;status?:string;request?:string;session?:string;from?:number;to?:number};
type Apply=(model:Model,config:Protocol)=>void;
const path='/admin/request-capture/history';
const options=['adaptive','openai','qwen','qwen-json','qwen25','deepseek','deepseek-v3','deepseek-v31','deepseek-v4','deepseek-v4-json','field-auto','deepseek-v41','glm']
  .map(value=>({label:value==='adaptive'?'V6 自适应':value==='field-auto'?'现场兼容 · 试用正文混排':value,value}));
class HistoryUnavailable extends Error {}

// Only the list POST is replayed. Never retry a surrounding pin, export or diagnosis.
async function readHistory(body:unknown,signal:AbortSignal):Promise<Listing>{
  const payload=JSON.stringify(body);
  for(const delay of [0,300,900]){
    if(delay)await new Promise(resolve=>setTimeout(resolve,delay));
    signal.throwIfAborted();
    const timeout=AbortSignal.timeout(10000);
    let response:Response|undefined;
    try{
      response=await fetch(path,{method:'POST',headers:{'content-type':'application/json'},
        body:payload,signal:AbortSignal.any([signal,timeout])});
      if([502,503,504].includes(response.status)){
        await response.body?.cancel();
        continue;
      }
      return await decode<Listing>(response);
    }catch(e){
      signal.throwIfAborted();
      if(response&&!response.ok)throw e;
      if(!(e instanceof TypeError)&&!timeout.aborted)throw e;
    }
  }
  throw new HistoryUnavailable('请求日志暂时无法加载，已自动重试 2 次。请检查网络后重试。');
}
async function post<T>(action:string,body:unknown):Promise<T>{
  const zip=body instanceof File;
  const res=await fetch(path+action,{method:'POST',headers:{'content-type':zip?'application/zip':'application/json'},
    body:zip?body:JSON.stringify(body)});
  return decode<T>(res,action);
}
async function decode<T>(res:Response,action?:string):Promise<T>{
  if(res.status===401)window.dispatchEvent(new Event('gateway-logout'));
  if(!res.ok)throw Error((await res.json()).error?.message??'请求失败');
  if(action==='/export')return await res.blob() as T;
  return res.json();
}
function Json({value}:{value:unknown}){
  return <pre className="code" style={{maxHeight:'52vh',overflow:'auto'}}>{JSON.stringify(value,null,2)}</pre>;
}
function validationText(detail:Report['validation']){
  if(!detail)return '';
  const rule:Record<string,string>={required:'缺少必填参数',type:'参数类型不符',additionalProperties:'包含未声明参数',
    enum:'值不在可选范围',const:'固定值不符',pattern:'格式不符',json:'参数 JSON 不完整',validation:'校验未通过',
    oneOf:'未唯一匹配参数结构',anyOf:'未匹配参数结构',minimum:'数值过小',maximum:'数值过大',
    minLength:'文本过短',maxLength:'文本过长',minItems:'数组项过少',maxItems:'数组项过多'};
  const types:Record<string,string>={boolean:'布尔值',array:'数组',integer:'整数',number:'数值',object:'对象',string:'字符串',null:'空值'};
  if(detail.rule==='type'&&detail.expected&&detail.received)
    rule.type='需要'+types[detail.expected]+'，收到'+types[detail.received];
  return (detail.ordinal?'第 '+detail.ordinal+' 个调用 · ':'')+(rule[detail.rule]??detail.rule);
}
function Reports({rows}:{rows:Report[]}){
  const label=(value:string)=>({unobserved:'未观察到',unseparated:'未分离',separated:'已分离',done:'已结束','missing-done':'未记录 [DONE]',
    text:'正文',incomplete:'不完整',rejected:'已拒绝',unavailable:'不可用','no-output':'无输出'} as Record<string,string>)[value]??value;
  return <Table size="small" rowKey="id" dataSource={rows} scroll={{x:1450}}
    expandable={{expandedRowRender:r=><>
      {r.normalizedCalls&&<p>网关对 {r.normalizedCalls} 个工具调用的参数做了类型转换，转换后通过完整声明校验。此项不代表工具已执行。</p>}
      {r.issue==='parameters'&&<p>现场参数校验失败。{validationText(r.validation)||'这条记录没有保存具体校验规则。'} 请核对工具声明与对应调用的参数。脱敏回放只保留部分约束。</p>}
      {r.sse==='missing-done'&&<p>{r.fragmentsExpired?'原始分片已过期。':'未记录流结束标记。校验提前拒绝也可能中止读取，仅凭此项无法确认上游截断。'}</p>}
      <Json value={r}/></>}} columns={[
      {title:'请求',render:(_,r)=>r.id.slice(0,8)},
      {title:'HTTP / 结束',render:(_,r)=><>{r.status}{r.upstreamStatus?'（上游 '+r.upstreamStatus+'）':''} · {r.fragmentsExpired?'分片已过期':label(r.sse)}{r.limited?' · 部分':''}</>},
      {title:'线索',render:(_,r)=>validationText(r.validation)||(r.issue?({parameters:'参数校验失败',truncated:'截断',unknown:'未识别标记',marker:'正文含工具标记',http:'上游 HTTP 错误',protocol:'协议错误',cancelled:'取消',other:'其他错误'})[r.issue]:'—')},
      {title:'识别 / 推理',render:(_,r)=>r.results.map(v=>label(v.detected)+' · '+label(v.reasoning)).join(', ')||r.issue||'无输出'},
      {title:'网关记录',render:(_,r)=><>{r.results.map(v=>label(v.actual)).join(', ')}{r.normalizedCalls?' · 已规范化 '+r.normalizedCalls+' 个调用':''}</>},
      {title:'原配置回放',render:(_,r)=>r.results.map(v=>label(v.current)+(v.replayValidation?' · '+validationText(v.replayValidation):v.rejection?' ['+v.rejection+']':'')).join(', ')},
      {title:'比对',render:(_,r)=>r.results.map(v=>v.matches==null?'证据不足':v.matches?'一致':'有差异').join(', ')},
      {title:'试用解析器 / 结果',render:(_,r)=>r.results.map(v=>v.trial+(v.prefilled?' · 预填推理':'')+' · '+label(v.tested)+(v.trialValidation?' · '+validationText(v.trialValidation):v.trialRejection?' ['+v.trialRejection+']':'')).join(', ')},
      {title:'建议',render:(_,r)=>r.issue==='parameters'?'核对工具参数与声明':r.results.map(v=>v.suggested?.tools??'保留配置').join(', ')}
    ]}/>;
}
const modes={continuous:'连续捕获',once:'单次捕获',task:'按任务捕获',session:'按会话捕获',off:'仅元数据'};
type Policy=StoredPolicy & {deep?:boolean;scopeClient?:string};
function bytes(n:number){
  if(n<1024)return n+' B';
  if(n<1048576)return (n/1024).toFixed(1)+' KiB';
  if(n<1073741824)return (n/1048576).toFixed(1)+' MiB';
  return (n/1073741824).toFixed(2)+' GiB';
}
function CaptureSettings({listing,config,refresh}:{listing:Listing;config:Config;refresh:()=>Promise<void>}){
  const [open,setOpen]=useState(false);
  const [err,setErr]=useState('');
  const [form]=Form.useForm<Policy>();
  const mode=Form.useWatch('mode',form);
  const targeted=mode==='task'||mode==='session';
  const p=listing.policy;
  const [stats,setStats]=useState(listing.storage);
  const [warning,setWarning]=useState('');
  const [changed,setChanged]=useState(false);
  useEffect(()=>{
    setStats(listing.storage);setChanged(false);
    let active=true;
    const timer=setInterval(async()=>{
      if(document.hidden)return;
      try{
        const next=await post<{storage:Storage;version:number}>('/stats',{});
        if(active){setStats(next.storage);setChanged(next.version!==p.version);setWarning('');}
      }catch{if(active)setWarning('捕获服务暂不可用，统计可能过期');}
    },15000);
    return ()=>{active=false;clearInterval(timer);};
  },[listing]);
  const cleanup=async(purge:boolean)=>{
    try{await post('/clean',{purge});setWarning('');await refresh();}
    catch(e){setWarning((e as Error).message);}
  };
  return <>
  <div className="capture-bar">
    <Space wrap>
      <strong>报文存储</strong>
      <Tag color={stats.paused?'orange':p.mode==='off'?'default':'green'}>{stats.paused?'磁盘保护 · 暂停写入':p.deepUntil?'深度诊断':modes[p.mode]}</Tag>
      {p.deepUntil&&<span>截至 {new Date(p.deepUntil).toLocaleString()}</span>}
      {p.principal&&<Tag>{listing.principals.find(c=>c.value===p.principal)?.label??'绑定已变更'}</Tag>}
      {p.client&&<Tag>{listing.clients.find(c=>c.value===p.client)?.label??'客户端已变更'}</Tag>}
      {p.model&&<Tag>{p.model}</Tag>}
      {p.target&&<Tag>目标 · {p.target.slice(0,10)}</Tag>}
      <Typography.Text type="secondary">正常 {p.hours} 小时 · 异常 {p.errorHours} 小时 · SSE {p.sseHours} 小时</Typography.Text>
    </Space>
    <Space wrap>
      <Button onClick={()=>cleanup(false)}>清理过期报文</Button>
      <Popconfirm title="永久清除所有未保留的历史报文？" description="所有客户端都会受到影响。监控元数据不受影响。" okText="确认清除" cancelText="取消" onConfirm={()=>cleanup(true)}>
        <Button danger>清除未保留报文</Button>
      </Popconfirm>
      <Button onClick={()=>{setErr('');setOpen(true);}}>捕获设置</Button>
    </Space>
    <div className="capture-stats">
      {Object.entries({'存储占用':bytes(stats.used)+' / '+bytes(p.mib*1048576),'磁盘剩余':bytes(stats.free),
        '最早记录':stats.oldest?new Date(stats.oldest).toLocaleString():'—','已捕获请求':stats.count,
        '绑定会话':stats.sessions,'异常请求':stats.errors,'部分报文':stats.partial,'待写入':stats.queued,'本次运行丢失':stats.lost,
        '最近清理':new Date(stats.lastClean).toLocaleTimeString()}).map(([k,v])=>
        <div key={k}><span>{k}</span><strong style={{color:k==='本次运行丢失'&&v?'#b54708':undefined}}>{v}</strong></div>)}
    </div>
    <Typography.Text type="secondary">压缩文件 {bytes(stats.compressed)} · 磁盘保护线 {bytes(stats.reserve)} · 队列峰值 {bytes(stats.peak)} · 每 15 秒刷新统计</Typography.Text>
    {!!stats.failures.length&&<details className="full"><summary>最近丢失的请求</summary>
      {stats.failures.map(f=><div key={f.id}>{new Date(f.time).toLocaleString()}　{f.id}　{f.reason}</div>)}</details>}
    <Modal width={760} open={open} title="历史捕获设置" destroyOnHidden onCancel={()=>setOpen(false)} footer={null}>
      <Form form={form} layout="vertical" initialValues={{...p,scopeClient:p.principal??p.client,deep:!!p.deepUntil,target:undefined}} clearOnDestroy
        onFinish={async values=>{
          try{
            const {scopeClient,...base}=values;
            const bound=listing.principals.some(c=>c.value===scopeClient);
            await post('/policy',{...base,principal:bound?scopeClient:undefined,client:bound?undefined:scopeClient,
              version:p.version,target:targeted?values.target:undefined});
            setOpen(false);await refresh();
          }catch(e){setErr((e as Error).message);}
        }}>
        <Form.Item name="mode" label="捕获方式" extra={!listing.principals.length?'当前没有绑定租户和用户的 Runtime 客户端，可单次或连续捕获。':undefined}>
          <Radio.Group onChange={e=>{
            if(['task','session'].includes(e.target.value)&&!listing.principals.some(c=>c.value===form.getFieldValue('scopeClient')))
              form.setFieldValue('scopeClient',undefined);
          }} options={Object.entries(modes).map(([value,label])=>({value,label,
            disabled:!listing.principals.length&&['task','session'].includes(value)}))}/></Form.Item>
        <Form.Item name="scopeClient" label={targeted?'绑定客户端':'限定客户端'} rules={[{required:targeted,message:'请选择可信客户端'}]}>
          <Select allowClear showSearch optionFilterProp="label" placeholder={targeted?'请选择绑定客户端':'全部客户端'}
            options={targeted?listing.principals:[...listing.principals,...listing.clients.filter(c=>!c.bound)]}/>
        </Form.Item>
        {targeted&&<Form.Item name="target" preserve={false} label={mode==='task'?'Runtime 任务 ID':'Runtime 会话 ID'}
          rules={[{required:true,pattern:/^[A-Za-z0-9_-]{1,128}$/,message:'请输入原始 Runtime ID'}]}>
          <Input autoComplete="off" placeholder="输入原始标识，保存后仅保留匿名值"/>
        </Form.Item>}
        {mode==='session'&&<Form.Item name="deep" valuePropName="checked" preserve={false} label="深度诊断（仅当前指定会话，额外记录耗时和请求大小，到期后切换为仅元数据）"><Switch/></Form.Item>}
        <Form.Item name="model"  label="限定模型"><Select allowClear placeholder="全部模型" options={config.models.map(m=>({value:m.alias,label:m.alias}))}/></Form.Item>
        <Space wrap>{([
          ['hours','正常报文（小时）',8760],['errorHours','异常报文（小时）',8760],['sseHours','SSE 分片（小时）',8760],['pinHours','保留会话（小时）',8760],
          ['metadataHours','监控索引（小时）',8760],['debugHours','深度诊断（小时）',24],['requestKiB','单请求上限 KiB',4096],['count','记录上限',5000000],
          ['mib','存储上限 MiB',1048576],['freeMiB','最低剩余 MiB',10485760],['freePercent','最低剩余 %',95]
        ] as const).map(([name,label,max])=>
          <Form.Item key={name} name={name} label={label} rules={[{required:true,type:'number',min:1,max}]}>
            <InputNumber min={1} max={max} precision={0} style={{width:159}}/>
          </Form.Item>)}</Space>
        <Alert showIcon type="warning" message="空间保护取两项最低剩余中的较大值。容量到 90% 时清理至 80%，优先淘汰未保留的报文。缩小上限可能立即删除历史。仅元数据会暂停新报文留存，临时预览独立控制。"/>
        {err&&<Alert type="error" message={err}/>}
        <Button type="primary" htmlType="submit" style={{marginTop:16}}>保存捕获设置</Button>
      </Form>
    </Modal>
  </div>
  {warning&&<Alert type="warning" message={warning}/>}
  {changed&&<Alert type="info" message="捕获设置已变化，请点击查询历史刷新"/>}
  </>;
}
export function CaptureHistory({config,apply,only}:{config:Config;apply:Apply;only?:Model}){
  const [filter,setFilter]=useState<Filters>({model:only?.alias});
  const [pageSize,setPageSize]=useState(10);
  const [applied,setApplied]=useState<Filters>({model:only?.alias});
  const [listing,setListing]=useState<Listing>();
  const [ids,setIds]=useState<React.Key[]>([]);
  const [invalidSelection,setInvalidSelection]=useState(false);
  const [parser,setParser]=useState<string>();
  const [file,setFile]=useState<File>();
  const [timeline,setTimeline]=useState<Entry[]>();
  const short=(v?:string)=>v?<Typography.Text title={v} copyable={{text:v}}>{v.slice(0,8)}</Typography.Text>:'—';
  const view=(r:Entry)=>work(async()=>setDetail(await post<RecordView>('/detail',{id:r.id})));
  const pin=(r:Entry)=>work(async()=>{
    await post('/pin',{id:r.id,keep:!(r.pin>Date.now())});
    setListing(await readHistory({...applied,page:listing?.page??1,size:pageSize},controller.current.signal));
    const current=(await post<{rows:Entry[]}>('/timeline',{id:r.id})).rows;
    setTimeline(previous=>previous?.[0].id===r.id?current:previous);
  });
  const [detail,setDetail]=useState<RecordView>();
  const [reports,setReports]=useState<Report[]>();
  const [source,setSource]=useState<Entry>();
  const [error,setError]=useState('');
  const [busy,setBusy]=useState(false);
  const controller=React.useRef(new AbortController());
  const [retry,setRetry]=useState<()=>void>();
  async function work(fn:()=>Promise<void>,repeat?:()=>void){
    const {signal}=controller.current;
    setError('');setRetry(undefined);setBusy(true);
    try{await fn();}catch(e){
      if(signal.aborted)return;
      setError((e as Error).message);
      if(e instanceof HistoryUnavailable)setRetry(()=>repeat);
    }finally{if(!signal.aborted)setBusy(false);}
  }
  async function review(row:Entry,trial=parser){
    setReports(undefined);setSource(undefined);
    const report=await post<Report>('/diagnose',{id:row.id,parser:trial});
    setSource(row);setReports([report]);
  }
  const load=()=>work(async()=>{
    setReports(undefined);setSource(undefined);
    const result=await readHistory({...filter,page:1,size:pageSize},controller.current.signal);
    setApplied(filter);
    setListing(result);setIds([]);setInvalidSelection(false);
    if(only&&result.rows.length)await review(result.rows[0]);
  },()=>void load());
  const turn=(page:number,size:number)=>work(async()=>{
    const result=await readHistory({...applied,page:size===pageSize?page:1,size},controller.current.signal);
    setListing(result);setPageSize(size);
  },()=>void turn(page,size));
  useEffect(()=>{
    const current=controller.current=new AbortController();
    void load();
    return ()=>current.abort();
  },[]);
  const save=(body:unknown)=>work(async()=>{
    const blob=await post<Blob>('/export',body);
    const a=document.createElement('a');
    a.href=URL.createObjectURL(blob);a.download='replay-'+Date.now()+'.zip';a.click();
    setTimeout(()=>URL.revokeObjectURL(a.href),1500);
  });
  const upload=(f:File)=>work(async()=>{
    setReports(undefined);setSource(undefined);
    if(f.size>16777472)throw Error('回放包超过 16 MiB');
    const result=await post<{rows:Report[]}>('/import'+(parser?'?parser='+encodeURIComponent(parser):''),f);
    setFile(f);setSource(undefined);setReports(result.rows);
  });
  const model=config.models.find(m=>m.alias===source?.model);
  const framework=config.services.find(s=>s.id===model?.service)?.framework.startsWith('litellm');
  const first=reports?.[0];
  const suggestion=first?.results.length===1&&!first.limited&&(!first.results[0].current.startsWith('calls/')||first.results[0].reasoning==='unseparated')?first.results[0].suggested:undefined;
  const dirty=JSON.stringify(filter)!==JSON.stringify(applied);
  const clientName=(r:Entry)=>listing?.clients.find(c=>c.value===r.client)?.label??('历史客户端 '+r.client.slice(0,8));
  const hint=dirty?'筛选条件已修改，请先查询历史。':!listing?'':!listing.storage.count
    ?'当前没有留存报文。请确认业务请求经过网关的 /v1/chat/completions，并检查捕获设置和保留时间。请求实验室与兼容性检测不计入历史捕获。'
    :!listing.total?'没有符合筛选条件的记录，请调整时间、客户端或模型。'
    :listing.total>2000?'超过 2000 条，请缩小范围。'
    :!listing.exportable?'结果含未绑定或不同身份的请求，请使用每行的“导出 ZIP”，或缩小筛选范围。':'';
  return <Space direction="vertical" className="full" size={12}>
    {!only&&listing&&<CaptureSettings listing={listing} config={config} refresh={load}/>}
    <Typography.Text type="secondary">单条导出无需绑定。批量导出仅限同一可信身份，按任务或会话导出还需 Runtime 标识。
      {listing&&'已配置 '+listing.clients.length+' 个客户端，其中 '+listing.principals.length+' 个已绑定。'}</Typography.Text>
    <Space wrap>
      <DatePicker.RangePicker placeholder={['开始时间','结束时间']} showTime onChange={v=>setFilter({...filter,from:v?.[0]?.valueOf(),to:v?.[1]?.valueOf()})}/>
      {!only&&<Select allowClear showSearch aria-label="筛选模型" placeholder="全部模型" style={{width:170}}
        options={config.models.map(m=>({value:m.alias,label:m.alias}))} onChange={model=>setFilter({...filter,model})}/>}
      <Input placeholder="网关或 Runtime 请求 ID" style={{width:195}} allowClear onChange={e=>setFilter({...filter,request:e.target.value.trim()})}/>
      <Select allowClear showSearch optionFilterProp="label" placeholder="全部客户端" aria-label="筛选客户端" style={{width:230}}
        options={listing?.clients.map(c=>({value:c.value,label:c.label+(c.bound?' · 已绑定':' · 单条导出')}))}
        onChange={client=>setFilter({...filter,client})}/>
      <Input placeholder="任务 ID 或匿名标识" style={{width:180}} allowClear onChange={e=>setFilter({...filter,task:e.target.value.trim()})}/>
      <Input placeholder="会话 ID 或匿名标识" style={{width:180}} allowClear onChange={e=>setFilter({...filter,session:e.target.value.trim()})}/>
      <Select aria-label="请求状态" placeholder="全部状态" allowClear style={{width:115}} options={[{value:'normal',label:'正常'},{value:'error',label:'异常'}]}
        onChange={status=>setFilter({...filter,status})}/>
      <Button onClick={load} loading={busy}>查询历史</Button>
    </Space>
    <Space wrap>
      <Button disabled={busy||!ids.length||invalidSelection||dirty} onClick={()=>save({scope:'selection',ids})}>导出勾选 ({ids.length})</Button>
      <Button disabled={busy||dirty||!listing?.exportable} onClick={()=>save({scope:'filter',filter:applied})}>按条件导出 ZIP</Button>
      <Select aria-label="离线解析器" style={{width:175}} placeholder="自动推荐解析器" allowClear options={options} value={parser} onChange={setParser}/>
      {!only&&<><label className="file">上传 ZIP 离线验证<input type="file" aria-label="上传回放包" disabled={busy} accept=".zip,application/zip"
        onChange={e=>{const f=e.target.files?.[0];e.target.value='';if(f)void upload(f);}}/></label>
        {file&&<Button onClick={()=>upload(file)} disabled={busy}>重新验证上传包</Button>}</>}
    </Space>
    {error&&<Alert type="error" message={error} showIcon
      description={retry&&listing?'下方保留上次查询结果。':undefined}
      action={retry&&<Button size="small" onClick={retry}>重试查询</Button>}/>}
    {hint&&<Alert type="info" message={hint} showIcon/>}
    {invalidSelection&&<Alert type="warning" message="所选记录未绑定同一可信身份，请只勾选一条或逐条导出。"/>}
    <Table size="small" rowKey="id" scroll={{x:1310}} dataSource={listing?.rows} loading={busy&&!listing}
      locale={!listing&&error?{emptyText:'请求日志加载失败'}:undefined} pagination={{
        current:listing?.page??1,total:listing?.total??0,pageSize,onChange:turn,disabled:busy,
        pageSizeOptions:[5,10,20,50,100],showSizeChanger:true,showQuickJumper:true,
        showTotal:(n,[start,end])=>start+'–'+end+' / 共 '+n+' 条'}}
      rowSelection={{preserveSelectedRowKeys:true,selectedRowKeys:ids,onChange:(keys,rows)=>{
        setIds(keys);setInvalidSelection(keys.length>1&&(!rows[0]?.principal||rows.some(r=>r?.principal!==rows[0].principal||r?.client!==rows[0].client)));
      }}} columns={[
        {title:'时间',render:(_,r)=>new Date(r.time).toLocaleString()},
        {title:'模型',dataIndex:'model'},
        {title:'客户端',render:(_,r)=><>{clientName(r)}<br/><Tag>{r.principal?'已绑定':'单条导出'}</Tag></>},
        {title:'请求 ID',render:(_,r)=>short(r.id)},
        {title:'任务 ID',render:(_,r)=>short(r.task)},
        {title:'会话 ID',render:(_,r)=>short(r.session)},
        {title:'状态',render:(_,r)=><><Tag color={r.outcome==='normal'?'green':'red'}>{r.status}{r.limited?' 部分':''}</Tag>{r.pin>Date.now()&&<Tag color="blue">已保留</Tag>}</>},
        {title:'操作',fixed:'right',width:450,render:(_,r)=><Space size={4}>
          <Button size="small" onClick={()=>view(r)}>详情</Button>
          <Button size="small" disabled={busy} onClick={()=>work(()=>review(r))}>离线诊断</Button>
          <Button size="small" onClick={()=>save({scope:'selection',ids:[r.id]})}>导出 ZIP</Button>
          <Button size="small" disabled={!r.principal||!r.task} onClick={()=>save({scope:'task',id:r.id})}>导出任务</Button>
          <Button size="small" disabled={!r.principal||!r.session} onClick={()=>work(async()=>setTimeline((await post<{rows:Entry[]}>('/timeline',{id:r.id})).rows))}>会话详情</Button>
          <Button size="small" disabled={!r.principal||!r.session} onClick={()=>save({scope:'session',id:r.id})}>导出会话</Button>
        </Space>}
      ]}/>
    {reports&&<Card size="small" title={source?'历史诊断 · '+source.model:'导入回放 · '+reports.length+' 条'}>
      <Typography.Paragraph>仅复现脱敏后的协议结构。参数值、部分 Schema 约束及精确分片边界可能改变。未调用模型或执行工具。</Typography.Paragraph>
      <Reports rows={reports}/>
      {source&&model&&suggestion&&!framework&&<Button onClick={()=>apply(model,suggestion)}>预填建议配置</Button>}
    </Card>}
    <Modal title="会话详情 · 按请求开始时间排列" open={!!timeline} width={1030} onCancel={()=>setTimeline(undefined)}
      footer={timeline?.length?<Space>
        {timeline[0].pin>Date.now()&&<span>保留到 {new Date(timeline[0].pin).toLocaleString()}</span>}
        <Button disabled={busy} onClick={()=>pin(timeline[0])}>{timeline[0].pin>Date.now()?'取消保留':'保留当前会话'}</Button>
        <Button type="primary" onClick={()=>save({scope:'session',id:timeline[0].id})}>导出完整会话 ZIP</Button></Space>:null}>
      {timeline?.length&&<>
        <Typography.Paragraph>客户端 {clientName(timeline[0])}　会话 {timeline[0].session}　共 {timeline.length} 条</Typography.Paragraph>
        <Table size="small" rowKey="id" dataSource={timeline} pagination={{pageSize:8}} columns={[
          {title:'序号',render:(_,r)=>timeline.indexOf(r)+1},
          {title:'开始时间',render:(_,r)=>new Date(r.time).toLocaleString()},
          {title:'模型',dataIndex:'model'},
          {title:'任务',render:(_,r)=>short(r.task)},
          {title:'请求',render:(_,r)=>short(r.requestId??r.id)},
          {title:'尝试',render:(_,r)=>short(r.attempt)},
          {title:'状态',render:(_,r)=><Tag color={r.outcome==='normal'?'green':'red'}>{r.status}</Tag>},
          {title:'操作',render:(_,r)=><Space><Button size="small" onClick={()=>view(r)}>报文详情</Button>
            <Button size="small" onClick={()=>{setTimeline(undefined);void work(()=>review(r));}}>诊断</Button></Space>}
        ]}/>
      </>}
    </Modal>
    <Modal open={!!detail} width={920} title="请求详情 · 脱敏结构" onCancel={()=>setDetail(undefined)} footer={null} destroyOnHidden>
      {detail?.fragmentsExpired&&<Alert type="warning" message="SSE 分片已过期，当前仅保留合并结果"/>}
      {detail&&<Tabs items={Object.entries({'原始请求':detail.inbound,'转发请求':detail.forwarded,'上游响应':detail.upstream,
        '网关结果':detail.gateway,'协议与关联':{...detail,inbound:undefined,forwarded:undefined,upstream:undefined,gateway:undefined}})
        .map(([key,value])=>({key,label:key,children:<Json value={value}/>}))}/>}
    </Modal>
    {!only&&<details><summary>最近 20 次回放操作审计 · 查询时更新</summary><Json value={listing?.audit}/></details>}
  </Space>;
}
