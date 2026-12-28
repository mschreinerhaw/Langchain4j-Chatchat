import React,{useEffect,useState} from 'react';
import {Alert,Button,Card,DatePicker,Form,Radio,InputNumber,Input,Modal,Select,Space,Table,Tabs,Tag,Typography} from 'antd';
import type {Config,Model} from '../server/config.js';
import type {RecordView,diagnoseRecord} from '../server/replay-package.js';
import type {Protocol} from '../protocol/compat-schema.js';

type Report=ReturnType<typeof diagnoseRecord>;
type Entry={principal?:string;task?:string;attempt?:string;requestId?:string;id:string;time:number;model:string;status:number;session?:string;outcome:string;limited:number};
type Listing={rows:Entry[];page:number;total:number;principals:{value:string;label:string}[];policy:Policy;audit:unknown[]};
type Filters={principal?:string;task?:string;model?:string;status?:string;request?:string;session?:string;from?:number;to?:number};
type Apply=(model:Model,config:Protocol)=>void;
const path='/admin/request-capture/history';
const options=['openai','qwen','qwen-json','qwen25','deepseek','deepseek-v3','deepseek-v31','deepseek-v4','deepseek-v41','glm']
  .map(value=>({label:value,value}));
async function post<T>(action:string,body:unknown):Promise<T>{
  const zip=body instanceof File;
  const res=await fetch(path+action,{method:'POST',headers:{'content-type':zip?'application/zip':'application/json'},
    body:zip?body:JSON.stringify(body)});
  if(res.status===401)window.dispatchEvent(new Event('gateway-logout'));
  if(!res.ok)throw Error((await res.json()).error?.message??'请求失败');
  if(action==='/export')return await res.blob() as T;
  return res.json();
}
function Json({value}:{value:unknown}){
  return <pre className="code" style={{maxHeight:'52vh',overflow:'auto'}}>{JSON.stringify(value,null,2)}</pre>;
}
function Reports({rows}:{rows:Report[]}){
  const label=(value:string)=>({unobserved:'未观察到',unseparated:'未分离',separated:'已分离',done:'已结束','missing-done':'缺结束标记',
    text:'正文',incomplete:'不完整',rejected:'已拒绝',unavailable:'不可用','no-output':'无输出'} as Record<string,string>)[value]??value;
  return <Table size="small" rowKey="id" dataSource={rows} scroll={{x:920}}
    expandable={{expandedRowRender:r=><Json value={r}/>}} columns={[
      {title:'请求',render:(_,r)=>r.id.slice(0,8)},
      {title:'HTTP / 结束',render:(_,r)=><>{r.status} · {label(r.sse)}{r.limited?' · 部分':''}</>},
      {title:'线索',render:(_,r)=>r.issue?({parameters:'参数校验失败',truncated:'截断',unknown:'未识别标记',marker:'正文含工具标记',http:'上游 HTTP 错误',protocol:'协议错误',cancelled:'取消',other:'其他错误'})[r.issue]:'—'},
      {title:'识别 / 推理',render:(_,r)=>r.results.map(v=>label(v.detected)+' · '+label(v.reasoning)).join(', ')||r.issue||'无输出'},
      {title:'网关记录',render:(_,r)=>r.results.map(v=>label(v.actual)).join(', ')},
      {title:'原配置回放',render:(_,r)=>r.results.map(v=>label(v.current)).join(', ')},
      {title:'比对',render:(_,r)=>r.results.map(v=>v.matches?'一致':'有差异').join(', ')},
      {title:'试用解析器 / 结果',render:(_,r)=>r.results.map(v=>v.trial+' · '+label(v.tested)).join(', ')},
      {title:'建议',render:(_,r)=>r.results.map(v=>v.suggested?.tools??'保留配置').join(', ')}
    ]}/>;
}
const modes={continuous:'连续捕获',once:'单次捕获',task:'按任务捕获',session:'按会话捕获',off:'已关闭'};
type Policy={mode:keyof typeof modes;principal?:string;target?:string;model?:string;hours:number;count:number;mib:number;version:number};
function CaptureSettings({listing,config,refresh}:{listing:Listing;config:Config;refresh:()=>Promise<void>}){
  const [open,setOpen]=useState(false);
  const [err,setErr]=useState('');
  const [form]=Form.useForm<Policy>();
  const mode=Form.useWatch('mode',form);
  const targeted=mode==='task'||mode==='session';
  const p=listing.policy;
  return <div className="capture-bar">
    <Space wrap>
      <Tag color={p.mode==='off'?'default':'green'}>{modes[p.mode]}</Tag>
      <strong>历史捕获</strong>
      {p.principal&&<Tag>{listing.principals.find(c=>c.value===p.principal)?.label??'绑定已变更'}</Tag>}
      {p.model&&<Tag>{p.model}</Tag>}
      {p.target&&<Tag>目标 · {p.target.slice(0,10)}</Tag>}
      <Typography.Text type="secondary">保留 {p.hours} 小时 · {p.count} 条 · {p.mib} MiB，达到任一上限自动清理</Typography.Text>
    </Space>
    <Button onClick={()=>{setErr('');setOpen(true);}}>捕获设置</Button>
    <Modal open={open} title="历史捕获设置" destroyOnHidden onCancel={()=>setOpen(false)} footer={null}>
      <Form form={form} layout="vertical" initialValues={{...p,target:undefined}} clearOnDestroy
        onFinish={async values=>{
          try{
            await post('/policy',{...values,version:p.version,target:targeted?values.target:undefined});
            setOpen(false);await refresh();
          }catch(e){setErr((e as Error).message);}
        }}>
        <Form.Item name="mode" label="捕获方式"><Radio.Group options={Object.entries(modes).map(([value,label])=>({value,label:value==='off'?'关闭':label}))}/></Form.Item>
        <Form.Item name="principal" label="绑定客户端" rules={[{required:targeted,message:'请选择可信客户端'}]}>
          <Select allowClear placeholder="全部客户端" options={listing.principals}/>
        </Form.Item>
        {targeted&&<Form.Item name="target" preserve={false} label={mode==='task'?'Runtime 任务 ID':'Runtime 会话 ID'}
          rules={[{required:true,pattern:/^[A-Za-z0-9_-]{1,128}$/,message:'请输入原始 Runtime ID'}]}>
          <Input autoComplete="off" placeholder="输入原始标识，保存后仅保留匿名值"/>
        </Form.Item>}
        <Form.Item name="model" label="限定模型"><Select allowClear placeholder="全部模型" options={config.models.map(m=>({value:m.alias,label:m.alias}))}/></Form.Item>
        <Space wrap>{([['hours','保留小时',8760],['count','记录上限',2000],['mib','容量 MiB',15]] as const).map(([name,label,max])=>
          <Form.Item key={name} name={name} label={label} rules={[{required:true,type:'number',min:1,max}]}>
            <InputNumber min={1} max={max} precision={0} style={{width:133}}/>
          </Form.Item>)}</Space>
        <Alert showIcon type="warning" message="全局设置对后续请求生效。缩小上限会立即清理超出范围的历史，无法恢复。临时预览独立控制。"/>
        {err&&<Alert type="error" message={err}/>}
        <Button type="primary" htmlType="submit" style={{marginTop:16}}>保存捕获设置</Button>
      </Form>
    </Modal>
  </div>;
}
export function CaptureHistory({config,apply,only}:{config:Config;apply:Apply;only?:Model}){
  const [filter,setFilter]=useState<Filters>({model:only?.alias});
  const [pageSize,setPageSize]=useState(10);
  const [applied,setApplied]=useState<Filters>({model:only?.alias});
  const [listing,setListing]=useState<Listing>();
  const [ids,setIds]=useState<React.Key[]>([]);
  const [parser,setParser]=useState<string>();
  const [file,setFile]=useState<File>();
  const [timeline,setTimeline]=useState<Entry[]>();
  const short=(v?:string)=>v?<Typography.Text title={v} copyable={{text:v}}>{v.slice(0,8)}</Typography.Text>:'—';
  const view=(r:Entry)=>work(async()=>setDetail(await post<RecordView>('/detail',{id:r.id})));
  const [detail,setDetail]=useState<RecordView>();
  const [reports,setReports]=useState<Report[]>();
  const [source,setSource]=useState<Entry>();
  const [error,setError]=useState('');
  const [busy,setBusy]=useState(false);
  async function work(fn:()=>Promise<void>){
    setError('');setBusy(true);
    try{await fn();}catch(e){setError((e as Error).message);}finally{setBusy(false);}
  }
  async function review(row:Entry,trial=parser){
    setReports(undefined);setSource(undefined);
    const report=await post<Report>('/diagnose',{id:row.id,parser:trial});
    setSource(row);setReports([report]);
  }
  const load=()=>work(async()=>{
    setReports(undefined);setSource(undefined);
    const result=await post<Listing>('',{...filter,page:1,size:pageSize});
    setApplied(filter);
    setListing(result);setIds([]);
    if(only&&result.rows.length)await review(result.rows[0]);
  });
  const turn=(page:number,size:number)=>work(async()=>{
    const result=await post<Listing>('',{...applied,page:size===pageSize?page:1,size});
    setListing(result);setPageSize(size);
  });
  useEffect(()=>{void load();},[]);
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
  return <Space direction="vertical" className="full" size={12}>
    {!only&&listing&&<CaptureSettings listing={listing} config={config} refresh={load}/>}
    <Typography.Text type="secondary">仅关联同一可信身份下的 Runtime 记录。缺少绑定或标识的请求可单条查看和导出。会话仅含已留存的轮次。</Typography.Text>
    <Space wrap>
      <DatePicker.RangePicker placeholder={['开始时间','结束时间']} showTime onChange={v=>setFilter({...filter,from:v?.[0]?.valueOf(),to:v?.[1]?.valueOf()})}/>
      {!only&&<Select allowClear showSearch aria-label="筛选模型" placeholder="全部模型" style={{width:170}}
        options={config.models.map(m=>({value:m.alias,label:m.alias}))} onChange={model=>setFilter({...filter,model})}/>}
      <Input placeholder="网关或 Runtime 请求 ID" style={{width:195}} allowClear onChange={e=>setFilter({...filter,request:e.target.value.trim()})}/>
      <Select allowClear placeholder="绑定客户端" aria-label="筛选客户端" style={{width:155}} options={listing?.principals}
        onChange={principal=>setFilter({...filter,principal})}/>
      <Input placeholder="任务 ID 或匿名标识" style={{width:180}} allowClear onChange={e=>setFilter({...filter,task:e.target.value.trim()})}/>
      <Input placeholder="会话 ID 或匿名标识" style={{width:180}} allowClear onChange={e=>setFilter({...filter,session:e.target.value.trim()})}/>
      <Select aria-label="请求状态" placeholder="全部状态" allowClear style={{width:115}} options={[{value:'normal',label:'正常'},{value:'error',label:'异常'}]}
        onChange={status=>setFilter({...filter,status})}/>
      <Button onClick={load} loading={busy}>查询历史</Button>
    </Space>
    <Space wrap>
      <Button disabled={busy||!ids.length} onClick={()=>save({scope:'selection',ids})}>导出勾选 ({ids.length})</Button>
      <Button disabled={busy} onClick={()=>save({scope:'filter',filter})}>按条件导出 ZIP</Button>
      <Select aria-label="离线解析器" style={{width:175}} placeholder="自动推荐解析器" allowClear options={options} value={parser} onChange={setParser}/>
      {!only&&<><label className="file">上传 ZIP 离线验证<input type="file" aria-label="上传回放包" disabled={busy} accept=".zip,application/zip"
        onChange={e=>{const f=e.target.files?.[0];e.target.value='';if(f)void upload(f);}}/></label>
        {file&&<Button onClick={()=>upload(file)} disabled={busy}>重新验证上传包</Button>}</>}
    </Space>
    {error&&<Alert type="error" message={error} showIcon/>}
    {listing&&!listing.rows.length&&only&&<Alert type="info" message="暂无历史记录。可返回模型映射，手动确认发送一次轻量检测。"/>}
    <Table size="small" rowKey="id" scroll={{x:1310}} dataSource={listing?.rows} pagination={{
        current:listing?.page??1,total:listing?.total??0,pageSize,onChange:turn,disabled:busy,
        pageSizeOptions:[5,10,20,50,100],showSizeChanger:true,showQuickJumper:true,
        showTotal:(n,[start,end])=>start+'–'+end+' / 共 '+n+' 条'}}
      rowSelection={{preserveSelectedRowKeys:true,selectedRowKeys:ids,onChange:setIds}} columns={[
        {title:'时间',render:(_,r)=>new Date(r.time).toLocaleString()},
        {title:'模型',dataIndex:'model'},
        {title:'客户端',render:(_,r)=>listing?.principals.find(c=>c.value===r.principal)?.label??'未绑定'},
        {title:'请求 ID',render:(_,r)=>short(r.id)},
        {title:'任务 ID',render:(_,r)=>short(r.task)},
        {title:'会话 ID',render:(_,r)=>short(r.session)},
        {title:'状态',render:(_,r)=><Tag color={r.outcome==='normal'?'green':'red'}>{r.status}{r.limited?' 部分':''}</Tag>},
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
      footer={timeline?.length?<Button type="primary" onClick={()=>save({scope:'session',id:timeline[0].id})}>导出完整会话 ZIP</Button>:null}>
      {timeline?.length&&<>
        <Typography.Paragraph>客户端 {listing?.principals.find(c=>c.value===timeline[0].principal)?.label}　会话 {timeline[0].session}　共 {timeline.length} 条</Typography.Paragraph>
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
      {detail&&<Tabs items={Object.entries({'原始请求':detail.inbound,'转发请求':detail.forwarded,'上游响应':detail.upstream,
        '网关结果':detail.gateway,'协议与关联':{...detail,inbound:undefined,forwarded:undefined,upstream:undefined,gateway:undefined}})
        .map(([key,value])=>({key,label:key,children:<Json value={value}/>}))}/>}
    </Modal>
    {!only&&<details><summary>最近 20 次回放操作审计 · 查询时更新</summary><Json value={listing?.audit}/></details>}
  </Space>;
}
