import { Button, Col, Form, InputNumber, Row, Select, Typography } from 'antd';
import { fields, names, outputField } from '../protocol/parameters.js';

function Parameter({index, remove}: {index:number; remove:()=>void}) {
  const form = Form.useFormInstance();
  const path = ['requestParameters', index];
  const name = Form.useWatch('requestParameters', form)?.[index]?.name as keyof typeof fields | undefined;
  const numeric = name && fields[name];
  const flag = name?.endsWith('enable_thinking');
  const cap = name && outputField(name);
  return <Row gutter={8} align="top">
    <Col xs={24} sm={10}><Form.Item name={[index,'name']} rules={[{required:true,message:'请选择参数'}]}>
      <Select showSearch aria-label="参数名" placeholder="选择参数" options={names.map(value=>({value}))}
        onChange={()=>{form.setFieldValue([...path,'value'],undefined);form.setFieldValue([...path,'mode'],'default');}}/>
    </Form.Item></Col>
    <Col xs={10} sm={6}><Form.Item name={[index,'mode']} rules={[{required:true}]}>
      <Select aria-label="应用方式" options={[{value:'default',label:'缺失时补充'},
        cap ? {value:'cap',label:'限制上限'} : {value:'override',label:'覆盖请求'}]}/>
    </Form.Item></Col>
    <Col xs={10} sm={5}><Form.Item name={[index,'value']} rules={[{validator:(_,v)=>name && fields[name].safeParse(v).success
      ? Promise.resolve() : Promise.reject(new Error('请检查参数值'))}]}>
      {flag ? <Select aria-label="参数值" options={[{value:true,label:'开启'},{value:false,label:'关闭'}]}/> :
        name==='reasoning_effort' ? <Select aria-label="参数值" options={fields.reasoning_effort.options.map(value=>({value}))}/> :
        <InputNumber aria-label="参数值" style={{width:'100%'}} placeholder="数值" disabled={!name}
          min={numeric && 'minValue' in numeric ? numeric.minValue ?? undefined : undefined}
          max={numeric && 'maxValue' in numeric ? numeric.maxValue ?? undefined : undefined}/>}
    </Form.Item></Col>
    <Col xs={4} sm={3}><Button type="link" danger onClick={remove}>删除</Button></Col>
  </Row>;
}

export function RequestParameters() {
  return <Form.List name="requestParameters" rules={[{validator:async(_,items=[])=>{
    const keys=items.map((p:{name:string})=>outputField(p.name)?'output':p.name);
    if(new Set(keys).size!==keys.length) throw Error('参数不能重复，最大输出字段只能选择一个。');
  }}]}>
    {(rows,{add,remove},{errors})=><section style={{marginBottom:20}}>
      <Typography.Text strong>模型请求高级参数</Typography.Text>
      <Typography.Paragraph type="secondary">仅作用于当前映射，在协议适配后生效，含 DIRECT 模式。建议优先补充缺失值。限制上限不会提高已有输出额度。</Typography.Paragraph>
      {rows.map(row=><Parameter key={row.key} index={row.name} remove={()=>remove(row.name)}/>)}
      <Form.ErrorList errors={errors}/>
      <Button type="dashed" block disabled={rows.length>=names.length-1} onClick={()=>add({mode:'default'})}>＋ 添加请求参数</Button>
    </section>}
  </Form.List>;
}
