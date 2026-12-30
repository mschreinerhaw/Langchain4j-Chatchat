import {useState} from 'react';
import {Alert,Button,Modal,Select,Space,Table,Typography} from 'antd';
import type {Config} from '../server/config.js';
import {bundleSchema,embedding,type Preset} from '../protocol/model-limits.js';

export function LimitLibrary({config,publish,download}:{config:Config;publish:(next:Config)=>Promise<void>;download:(name:string,data:unknown)=>void}){
  const [open,setOpen]=useState(false);
  const [id,setId]=useState<string>();
  const [draft,setDraft]=useState<Preset[]>();
  const [error,setError]=useState('');
  const [busy,setBusy]=useState(false);
  const svc=config.services.find(s=>s.id===id)??config.services[0];
  const saved=svc?.offlineLimits??[];
  const rows=draft??saved;
  const reset=()=>{setDraft(undefined);setError('');};
  const example=svc&&embedding(svc)?{id:'private-embedding',contextWindow:512}:
    {id:'private-chat',aliases:['my-chat'],contextWindow:32768,maxOutput:8192,budget:4096,name:'max_tokens'};
  async function read(file:File){
    setBusy(true);setError('');
    try{
      if(file.size>524288)throw Error('文件不能超过 512 KiB');
      const result=bundleSchema.safeParse(JSON.parse(await file.text()));
      if(!result.success){
        const issue=result.error.issues[0];
        throw Error('参数格式有误，请核对模板。'+issue.path.join('.')+' '+issue.message);
      }
      if(embedding(svc)&&result.data.models.some(r=>r.maxOutput))throw Error('向量服务只允许设置上下文窗口');
      setDraft(result.data.models);
    }catch(e){setError(e instanceof SyntaxError?'无法解析 JSON，请核对文件格式':(e as Error).message);}
    finally{setBusy(false);}
  }
  async function save(){
    if(!draft||busy)return;
    setBusy(true);
    try{
      await publish({...config,services:config.services.map(s=>s===svc?{...s,offlineLimits:draft}:s)});
      setOpen(false);reset();
    }catch(e){setError((e as Error).message);}
    finally{setBusy(false);}
  }
  return <>
    <Button disabled={!svc} onClick={()=>{reset();setOpen(true);}}>离线参数库</Button>
    <Modal open={open} title="离线参数库" width={860} confirmLoading={busy} okText="确认发布" cancelText="取消"
      okButtonProps={{disabled:!draft||!!error||busy}} onOk={save} onCancel={()=>{if(!busy)setOpen(false);}}>
      {svc&&<Space direction="vertical" className="full" size={12}>
        <Typography.Text>仅管理所选服务的自定义建议。导入将替换该服务的自定义库，不修改现有模型映射或内置库。</Typography.Text>
        <Select aria-label="参数库服务" style={{width:'100%'}} value={svc.id} disabled={busy} onChange={v=>{setId(v);reset();}}
          options={config.services.map(s=>({value:s.id,label:s.name+' · '+s.id}))}/>
        <Space wrap>
          <Button onClick={()=>download('model-limits-template.json',{version:1,models:[example]})}>下载模板</Button>
          <Button onClick={()=>download('model-limits.json',{version:1,models:saved})}>导出已发布参数</Button>
          <label>导入 JSON　<input type="file" accept=".json,application/json" disabled={busy} onChange={e=>{
            const file=e.target.files?.[0];e.target.value='';if(file)void read(file);
          }}/></label>
        </Space>
        {error&&<Alert showIcon type="error" message={error}/>}
        {draft&&<Alert type="warning" showIcon message={'待发布 '+draft.length+' 条，将替换原有 '+saved.length+' 条。请核对后发布。'}
          action={<Button onClick={reset} disabled={busy}>撤销更改</Button>}/>}
        <Table size="small" dataSource={rows} rowKey="id" pagination={{pageSize:6,showSizeChanger:false}} tableLayout="fixed"
          locale={{emptyText:'暂无自定义参数。可下载模板导入，也可在编辑映射时勾选记住参数。'}}
          columns={[
            ...(draft?[{title:'变更',width:70,render:(_:unknown,r:Preset)=>{
              const old=saved.find(row=>row.id===r.id);
              return !old?'新增':JSON.stringify(old)===JSON.stringify(r)?'保留':'修改';
            }}]:[]),
            {title:'上游 ID / 别名',render:(_,r)=><span style={{overflowWrap:'anywhere'}}>{[r.id,...r.aliases??[]].join(' · ')}</span>},
            {title:'上下文',dataIndex:'contextWindow',width:105},
            {title:'最大输出',dataIndex:'maxOutput',width:105},
            {title:'缺失时补充',width:190,render:(_,r)=>r.budget?(r.name??'max_tokens')+' = '+r.budget:'—'},
            {title:'操作',width:75,render:(_,r)=><Button type="link" danger disabled={busy} onClick={()=>setDraft(rows.filter(x=>x!==r))}>移除</Button>}
          ]}/>
        {draft&&saved.some(r=>!draft.some(n=>n.id===r.id))&&<Alert type="warning"
          message={'将移除：'+saved.filter(r=>!draft.some(n=>n.id===r.id)).map(r=>r.id).join('、')}/>}
        <Typography.Text type="secondary">按实际 ID 或明确指定的别名匹配，区分大小写。仅导出参数与型号，请勿在名称中填写敏感信息。发布后可在配置与审计中回滚整个配置版本。</Typography.Text>
      </Space>}
    </Modal>
  </>;
}
