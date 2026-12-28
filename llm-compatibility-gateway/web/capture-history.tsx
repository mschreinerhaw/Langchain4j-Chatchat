import React,{useEffect,useState} from 'react';
import {Alert,Button,Card,DatePicker,Input,Modal,Select,Space,Table,Tabs,Tag,Typography} from 'antd';
import type {Config,Model} from '../server/config.js';
import type {RecordView,diagnoseRecord} from '../server/replay-package.js';
import type {Protocol} from '../protocol/compat-schema.js';

type Report=ReturnType<typeof diagnoseRecord>;
type Entry={id:string;time:number;model:string;status:number;session?:string;outcome:string;limited:number};
type Listing={rows:Entry[];policy:{hours:number;count:number;mib:number};audit:unknown[]};
type Filters={model?:string;status?:string;request?:string;session?:string;from?:number;to?:number};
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
  return <Table size="small" rowKey="id" dataSource={rows} scroll={{x:920}}
    expandable={{expandedRowRender:r=><Json value={r}/>}} columns={[
      {title:'请求',render:(_,r)=>r.id.slice(0,8)},
      {title:'HTTP / 结束',render:(_,r)=><>{r.status} · {r.sse}{r.limited?' · 部分':''}</>},
      {title:'线索',render:(_,r)=>r.issue?({parameters:'参数校验失败',truncated:'截断',unknown:'未识别标记',marker:'正文含工具标记',http:'上游 HTTP 错误',protocol:'协议错误',cancelled:'取消',other:'其他错误'})[r.issue]:'—'},
      {title:'识别 / 推理',render:(_,r)=>r.results.map(v=>v.detected+' · '+v.reasoning).join(', ')||r.issue||'无输出'},
      {title:'网关记录',render:(_,r)=>r.results.map(v=>v.actual).join(', ')},
      {title:'原配置回放',render:(_,r)=>r.results.map(v=>v.current).join(', ')},
      {title:'比对',render:(_,r)=>r.results.map(v=>v.matches?'一致':'有差异').join(', ')},
      {title:'试用解析器 / 结果',render:(_,r)=>r.results.map(v=>v.trial+' · '+v.tested).join(', ')},
      {title:'建议',render:(_,r)=>r.results.map(v=>v.suggested?.tools??'保留配置').join(', ')}
    ]}/>;
}
export function CaptureHistory({config,apply,only}:{config:Config;apply:Apply;only?:Model}){
  const [filter,setFilter]=useState<Filters>({model:only?.alias});
  const [listing,setListing]=useState<Listing>();
  const [ids,setIds]=useState<React.Key[]>([]);
  const [parser,setParser]=useState<string>();
  const [file,setFile]=useState<File>();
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
    const result=await post<Listing>('',filter);
    setListing(result);setIds([]);
    if(only&&result.rows.length)await review(result.rows[0]);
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
    <Typography.Text type="secondary">自动保留授权转发的脱敏结构。{listing&&
      <>最多 {listing.policy.hours} 小时、{listing.policy.count} 条、{listing.policy.mib} MiB，先达到的限制生效。</>}
      会话仅包含同一客户端留存的关联记录。缺失、已过期或超限的内容无法还原。</Typography.Text>
    <Space wrap>
      <DatePicker.RangePicker showTime onChange={v=>setFilter({...filter,from:v?.[0]?.valueOf(),to:v?.[1]?.valueOf()})}/>
      {!only&&<Select allowClear showSearch aria-label="筛选模型" placeholder="全部模型" style={{width:170}}
        options={config.models.map(m=>({value:m.alias,label:m.alias}))} onChange={model=>setFilter({...filter,model})}/>}
      <Input placeholder="网关或 Runtime 请求 ID" style={{width:195}} allowClear onChange={e=>setFilter({...filter,request:e.target.value.trim()})}/>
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
    <Table size="small" rowKey="id" scroll={{x:1050}} dataSource={listing?.rows} pagination={{defaultPageSize:5,showTotal:n=>'共 '+n+' 条'}}
      rowSelection={{selectedRowKeys:ids,onChange:setIds}} columns={[
        {title:'时间',render:(_,r)=>new Date(r.time).toLocaleString()},
        {title:'模型',dataIndex:'model'},
        {title:'请求 ID',render:(_,r)=><Typography.Text copyable>{r.id}</Typography.Text>},
        {title:'会话',render:(_,r)=>r.session?<Typography.Text copyable={{text:r.session}}>{r.session.slice(0,10)}</Typography.Text>:'—'},
        {title:'状态',render:(_,r)=><Tag color={r.outcome==='normal'?'green':'red'}>{r.status}{r.limited?' 部分':''}</Tag>},
        {title:'操作',fixed:'right',render:(_,r)=><Space size={4}>
          <Button size="small" onClick={()=>work(async()=>setDetail(await post<RecordView>('/detail',{id:r.id})))}>详情</Button>
          <Button size="small" disabled={busy} onClick={()=>work(()=>review(r))}>离线诊断</Button>
          <Button size="small" onClick={()=>save({scope:'selection',ids:[r.id]})}>导出 ZIP</Button>
          <Button size="small" disabled={!r.session} onClick={()=>save({scope:'session',id:r.id})}>导出会话</Button>
        </Space>}
      ]}/>
    {reports&&<Card size="small" title={source?'历史诊断 · '+source.model:'导入回放 · '+reports.length+' 条'}>
      <Typography.Paragraph>仅复现脱敏后的协议结构。参数值、部分 Schema 约束及精确分片边界可能改变。未调用模型或执行工具。</Typography.Paragraph>
      <Reports rows={reports}/>
      {source&&model&&suggestion&&!framework&&<Button onClick={()=>apply(model,suggestion)}>预填建议配置</Button>}
    </Card>}
    <Modal open={!!detail} width={920} title="请求详情 · 脱敏结构" onCancel={()=>setDetail(undefined)} footer={null} destroyOnHidden>
      {detail&&<Tabs items={Object.entries({'原始请求':detail.inbound,'转发请求':detail.forwarded,'上游响应':detail.upstream,
        '网关结果':detail.gateway,'协议与关联':{...detail,inbound:undefined,forwarded:undefined,upstream:undefined,gateway:undefined}})
        .map(([key,value])=>({key,label:key,children:<Json value={value}/>}))}/>}
    </Modal>
    {!only&&<details><summary>最近 20 次回放操作审计 · 查询时更新</summary><Json value={listing?.audit}/></details>}
  </Space>;
}
