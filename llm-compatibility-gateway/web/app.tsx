import zhCN from 'antd/es/locale/zh_CN.js';
import {CaptureHistory} from './capture-history.js';
import { RequestParameters } from './request-parameters.js';
import { knownModels, recommend, savePreset, embedding, type Preset, type ListedModel } from '../protocol/model-limits.js';
import { LimitLibrary } from './limit-library.js';
import { outputField } from '../protocol/parameters.js';
import React, { useEffect, useRef, useState } from 'react';
import { createRoot } from 'react-dom/client';
import { Alert, AutoComplete, Button, Card, Checkbox, Col, ConfigProvider, Descriptions, Form, Input, InputNumber, Layout,
  Menu, Modal, Radio, Row, Select, Space, Statistic, Switch, Table, Tabs, Tag, Typography, message, theme } from 'antd';
import resetCss from 'antd/dist/reset.css?inline';
import layoutCss from './style.css?inline';
import type { Config, Model, Service } from '../server/config.js';
import type { Rule } from '../protocol/rules.js';
import { profileNames, type Profile } from '../protocol/profiles.js';
import { normalizeUpstreamUrl, upstreamEndpoint } from '../protocol/origin.js';
import { integrationBase, integrationCurl } from '../protocol/integration.js';
import { Certificates, ConsumerTrust, type TlsStatus } from './tls.js';
import { TrafficCharts } from './traffic.js';
import type { TrafficRange, TrafficTrend } from '../server/traffic.js';
import clineCatalog from './cline-models.json' with { type: 'json' };

type Revision = { version: number; config: Config; allowedOrigins?: string[]; apiBaseUrl?: string };
type ProbeResult = Awaited<ReturnType<typeof import('../server/protocol-probe.js').protocolProbe>>;
type Overview = { protocol:ReturnType<typeof import('../server/protocol-observation.js').protocolSummary>; overview: Record<string, string | number | null>; metrics: Record<string, unknown>[]; checks: Check[]; traffic: TrafficTrend };
type Check = { model: string; time: string; version: number; profile?: Profile; findings: Finding[] };
type Finding = { test: string; status: string; reason: string; httpStatus?: number; suggestion?: string; clineImpact?: string; evidence?: unknown[] };
type Trace = { stage: string; ms: number; value: any };
const json = (data: unknown) => JSON.stringify(data, null, 2);
const stages = { client: '标准客户端请求', upstream_request: '发送给上游的请求',
  upstream_response: '上游原始响应', gateway: '网关标准响应' };
const profileOptions = Object.entries(profileNames).map(([value, label]) => ({ value, label }));
const headers = { 'content-type': 'application/json' };
const title = { overview: '服务概览', services: '上游模型服务', models: '模型映射', rules: '兼容规则',
  lab: '请求实验室', checks: '兼容性检测', logs: '请求日志', tls: 'HTTPS 证书', integration: '接入配置', history: '配置与审计' };
const overviewRanges = [{ label: '最近 1 小时', value: '1h' }, { label: '最近 6 小时', value: '6h' },
  { label: '最近 24 小时', value: '24h' }];
type Page = keyof typeof title;
const sample = (model = '', stream = false, mode = 'chat') => ({
  model, stream, messages: [{ role: 'user', content: mode === 'reasoning' ? '解释 17 为什么是质数。' : '请回复：网关正常。' },
    ...(mode === 'multi' ? [{ role: 'assistant', content: '网关正常。' }, { role: 'user', content: '重复你之前的答复。' }] : [])],
  ...(mode === 'tool' ? { tools: [{ type: 'function', function: { name: 'gateway_echo', description: 'Echo a value',
    parameters: { type: 'object', properties: { value: { type: 'string' } } } } }], tool_choice: 'required' } : {}),
  ...(mode === 'params' ? { max_completion_tokens: 10, temperature: 0.7, parallel_tool_calls: false } : {}),
});
const emptyService = { id: '', name: '', origin: '', chatPath: '/v1/chat/completions', modelsPath: '/v1/models',
  authHeader: 'authorization', authPrefix: 'Bearer ', framework: 'openai', enabled: true, connectMs: 5000, concurrency: 16 };
const emptyModel = { alias: '', upstream: '', service: '', enabled: true, sseEnd: 'require_done', rules: [],
  capabilities: { tools: 'unverified', reasoning: 'unverified', vision: 'unverified', streaming: 'unverified' } };
const capLabels = { configured: '已配置', supported: '已实测支持', unsupported: '已实测不支持', unverified: '未验证' };
const capNames = { tools: '工具调用', reasoning: '推理内容', vision: '视觉输入', streaming: '流式',
  parallelTools: '并行工具调用', streamUsage: '流式用量回执' };

async function api<T>(path: string, method = 'GET', body?: unknown): Promise<T> {
  const response = await fetch('/admin/' + path, { method, headers: body === undefined ? undefined : headers,
    body: body === undefined ? undefined : JSON.stringify(body) });
  if (response.status === 401 && path !== 'login') window.dispatchEvent(new Event('gateway-logout'));
  const data = await response.json();
  if (!response.ok) throw new Error(data.error?.message ?? '请求失败');
  return data;
}

class StreamInterrupted extends Error {}
async function stream(path: string, body: unknown, signal: AbortSignal, receive: (record: Trace) => void, attempt?:string) {
  const response = await fetch('/admin/' + path, { method: 'POST',
    headers:attempt?{...headers,'x-lab-attempt':attempt}:headers, body: JSON.stringify(body), signal })
    .catch(()=>{ throw new StreamInterrupted('浏览器未收到管理接口的响应头'); });
  if (!response.ok) {
    if (response.status === 401) window.dispatchEvent(new Event('gateway-logout'));
    const failure=(await response.json().catch(()=>null))?.error;
    throw new Error(['管理接口 HTTP '+response.status,failure?.message||'请检查管理端访问地址和反向代理',failure?.code,
      response.headers.get('x-request-id')].filter(Boolean).join(' · '));
  }
  if(!response.body) throw new StreamInterrupted('管理接口返回空响应');
  const reader = response.body.getReader();
  const decoder = new TextDecoder();
  let pending = '';
  let complete = false;
  const consume=(line:string)=>{
    if(!line.trim())return;
    let record:Trace;
    try { record=JSON.parse(line); } catch { throw new StreamInterrupted('管理接口返回的数据不完整或格式不正确'); }
    if(!record || typeof record.stage!=='string') throw new StreamInterrupted('管理接口返回了未知格式');
    if(record.stage==='result')complete=true;
    receive(record);
  };
  try {
    while (true) {
      const { done, value } = await reader.read().catch(()=>{ throw new StreamInterrupted('接收管理接口响应时连接中断'); });
      if (done) break;
      pending += decoder.decode(value, { stream: true });
      const records = pending.split('\n');
      pending = records.pop()!;
      for (const line of records) consume(line);
    }
    consume(pending+decoder.decode());
    if(path==='check'&&!complete) throw new StreamInterrupted('未收到体检完成确认，请刷新查看已保存的结果');
    if(attempt&&!complete) throw new StreamInterrupted('连接已结束，但没有收到实验结果');
  } finally { reader.releaseLock(); }
}

const labSteps:Record<string,string>={
  accepted:'管理端已接收',client:'正在检查请求',transport:'网关接口已响应',
  upstream_request:'网关已发起上游请求',upstream_response:'已收到上游响应',gateway:'已生成网关响应',result:'实验已结束'
};
async function labStatus(id:string,signal:AbortSignal) {
  try {
    const response=await fetch('/admin/lab/status/'+id,{cache:'no-store',signal:AbortSignal.any([signal,AbortSignal.timeout(5000)])});
    if(response.status===401)return '管理会话已过期，请重新登录后查看请求日志。';
    if(!response.ok) return '状态查询返回 HTTP '+response.status+'，请检查管理端代理及访问权限。';
    const r=await response.json();
    if(r.stage==='unknown')return '管理端可访问，当前会话未查到受理记录。请检查浏览器或代理是否拦截了 POST /admin/lab。记录保留约 10 分钟。';
    return [labSteps[r.stage]||'已受理',r.status&&'HTTP '+r.status,r.code,r.disconnected&&'管理连接已断开',
      '管理请求 ID '+r.requestId,r.gatewayRequestId&&'网关请求 ID '+r.gatewayRequestId].filter(Boolean).join(' · ');
  } catch {
    return '无法查询受理状态。请检查 '+location.origin+' 的网络、HTTPS 证书和代理连接。';
  }
}

function download(filename: string, data: unknown) {
  const url = URL.createObjectURL(new Blob([json(data)], { type: 'application/json' }));
  const link = document.createElement('a');
  link.href = url;
  link.download = filename;
  link.click();
  setTimeout(() => URL.revokeObjectURL(url), 1000);
}

function Code({ value }: { value: string }) {
  return <pre className="code">{value}</pre>;
}
function Diff({ before, after }: { before: unknown; after: unknown }) {
  const fields = (value: unknown, path = '', entries = new Map<string, string>()) => {
    if (value && typeof value === 'object' && Object.keys(value).length) {
      for (const [key, item] of Object.entries(value)) fields(item, path ? path + '.' + key : key, entries);
    } else entries.set(path, json(value) ?? '—');
    return entries;
  };
  const left = fields(before);
  const right = fields(after);
  const changes = [...new Set([...left.keys(), ...right.keys()])].filter(key => left.get(key) !== right.get(key)).slice(0, 150);
  return <div className="diff">{changes.length ? changes.map(key => <div key={key}><strong>{key}</strong>
    {left.has(key) && <span className="removed">{left.get(key)}</span>}
    {right.has(key) && <span className="added">{right.get(key)}</span>}</div>) : <Typography.Text type="secondary">字段一致</Typography.Text>}</div>;
}
function Login({ onLogin }: { onLogin: () => Promise<void> }) {
  const [pending, setPending] = useState(false);
  const [error, setError] = useState('');
  return <main className="login">
    <Card className="login-card">
      <div className="brand-mark">G</div>
      <Typography.Title level={2}>LLM 兼容网关</Typography.Title>
      <Typography.Paragraph type="secondary">登录管理平台</Typography.Paragraph>
      <Form layout="vertical" onFinish={async ({ password }) => {
        setPending(true); setError('');
        try { await api('login', 'POST', { password }); await onLogin(); }
        catch (error) { setError(String((error as Error).message)); }
        finally { setPending(false); }
      }}>
        {error && <Alert type="error" message={error} showIcon />}
        <Form.Item name="password" label="管理员密码" rules={[{ required: true }]}>
          <Input.Password autoComplete="current-password" autoFocus />
        </Form.Item>
        <Button htmlType="submit" block type="primary" loading={pending}>登录</Button>
      </Form>
    </Card>
  </main>;
}

function App() {
  const [revision, setRevision] = useState<Revision>();
  const [ready, setReady] = useState(false);
  const [page, setPage] = useState<Page>('overview');
  const [status, setStatus] = useState<Overview>();
  const [trafficRange, setTrafficRange] = useState<TrafficRange>('1h');
  const refreshId = useRef(0);
  const [tls, setTls] = useState<TlsStatus>();
  const [error, setError] = useState('');
  const [historyModel,setHistoryModel]=useState<Model>();
  const [editor, setEditor] = useState<{ kind: 'model' | 'service'; key?: string; value: any }>();
  const [deletion, setDeletion] = useState<{ kind: 'model' | 'service'; key: string }>();
  const [modal,dialogs]=Modal.useModal();
  const [toast, context] = message.useMessage();
  const refresh = async () => {
    const id = ++refreshId.current;
    const next = await api<Overview>('overview?range=' + trafficRange);
    if (id === refreshId.current) setStatus(next);
  };
  const refreshTls = async () => setTls(await api<TlsStatus>('tls'));
  const load = async () => { setRevision(await api<Revision>('config')); await Promise.all([refresh(), refreshTls()]); };
  const attempt = async (operation: () => Promise<void>) => {
    setError('');
    try { await operation(); } catch (error) { setError((error as Error).message); }
  };
  useEffect(() => {
    const logout = () => {
      refreshId.current++;
      setHistoryModel(undefined);setRevision(undefined); setStatus(undefined); setTls(undefined); setEditor(undefined);
      setDeletion(undefined);
    };
    window.addEventListener('gateway-logout', logout);
    void load().catch(() => {}).finally(() => setReady(true));
    return () => window.removeEventListener('gateway-logout', logout);
  }, []);
  useEffect(() => {
    if (!revision || !['overview', 'logs', 'models'].includes(page)) return;
    const update = () => { void refresh().catch(() => {}); };
    update();
    const timer = setInterval(update, 6000);
    return () => clearInterval(timer);
  }, [page, revision, trafficRange]);
  useEffect(() => {
    if (!revision) return;
    const timer = setInterval(() => { void refreshTls().catch(() => {}); }, 60_000);
    return () => clearInterval(timer);
  }, [revision]);
  if (!ready) return null;
  if (!revision) return <Login onLogin={load} />;
  const { config, version } = revision;
  const trustFile = tls?.certificate?.hasCa ? tls.certificate.selfSigned ? 'gateway-server.crt' : 'gateway-ca.crt' : undefined;
  function applySuggestion(row:Model,suggestion:NonNullable<Model['protocol']>){
    if(config.services.find(s=>s.id===row.service)?.framework?.startsWith('litellm')){
      toast.warning('当前服务由 LiteLLM 转换协议。要使用建议的解析器，请先在模型映射中改选直连服务。');
      return;
    }
    setHistoryModel(undefined);
    setEditor({kind:'model',key:row.alias,value:{...row,processingMode:'CUSTOM',protocol:{...row.protocol,...suggestion}}});
  }
  function detect(row:Model){
    modal.confirm({title:'协议兼容性检测 · '+row.alias,
      content:'将通过通用配置向主上游发送一次流式请求，可能产生费用。不会执行工具、重试或发布配置。',
      okText:'发送一次',cancelText:'取消',
      onOk:()=>attempt(async()=>{
        const r=await api<ProbeResult>('protocol-probe','POST',{alias:row.alias,version});
        const content=<Space direction="vertical">
          <span>上游协议　{r.detected}　结束原因　{r.finish??'未收到'}</span>
          <span>推理分离　{{separated:'已分离',unobserved:'未观察到推理',unseparated:'未确认分离'}[r.reasoning as 'separated'|'unobserved'|'unseparated']}</span>
          <span>当前配置　{r.current?'已恢复唯一预期调用':'未验证通过'}</span>
          {r.error&&<Alert type="warning" message={r.error}/>}
          <span>{r.limited?'响应超出检测上限':r.framework?'由 LiteLLM 处理':r.suggested?
            '本次响应回放建议 '+JSON.stringify(r.suggested):'证据不足，保留原配置'}</span>
          <span>仅代表本次响应。预填后仍须核对规则并发布。</span>
        </Space>;
        const title='协议检测结果 · '+row.alias;
        if(!r.suggested||r.current&&r.reasoning!=='unseparated')modal.info({title,content});
        else modal.confirm({title,content,okText:'预填配置',cancelText:'保留原配置',
          onOk:()=>applySuggestion(row,r.suggested!)});
      })});
  }
  const publish = async (next: Config) => {
    const saved = await api<Revision>('config', 'PUT', { version, config: next });
    setRevision(saved); setEditor(undefined);
    void refresh().catch(() => {});
    if (editor?.kind !== 'model') { void toast.success('已发布配置 v' + saved.version); return; }
    try {
      const actual = await api<Revision>('config');
      const matches = actual.version === saved.version && next.models.every(expected => {
        const row = actual.config.models.find(m => m.alias === expected.alias);
        return row && row.protocol?.tools === expected.protocol?.tools &&
          row.protocol?.allowToolText === expected.protocol?.allowToolText;
      });
      setRevision(prev => !prev || prev.version <= actual.version ? actual : prev);
      if (matches) void toast.success('已发布配置 v' + saved.version + '，解析器与正文混排已回读核对');
      else modal.warning({title:'发布后配置不一致',content:'请刷新模型映射，核对版本、解析器和正文混排后再使用。'});
    } catch {
      modal.warning({title:'已发布，未能回读配置',content:'请刷新模型映射确认配置，无需重复发布。'});
    }
  };
  const remove = (kind: 'service' | 'model', key: string) => setDeletion({ kind, key });
  const go = (next: Page) => { setError(''); setPage(next); };
  const latest = (id: string) => status?.checks.find(check => check.model === id);
  let content: React.ReactNode;
  if (page === 'overview') {
    const overview = status?.overview ?? {};
    const trend = status?.traffic?.range === trafficRange ? status.traffic : undefined;
    const totals = trend?.totals;
    const cards = [
      { label: '模型服务', value: overview.configured }, { label: '已发布模型', value: overview.published },
      { label: '在线服务', value: overview.online }, { label: '异常服务', value: overview.unhealthy },
      { label: '当前并发', value: overview.active }, { label: '推理请求', value: totals?.requests },
      { label: '成功率', value: totals?.requests ? (100 * totals.success / totals.requests).toFixed(1) + '%' : undefined },
      { label: '平均耗时', value: totals?.averageMs, unit: 'ms' },
      { label: '首 Token 延迟', value: totals?.averageFirstTokenMs, unit: 'ms' },
    ];
    content = <>
      <div className="overview-toolbar">
        <span className="muted">按保留日志中的完成时间统计 · 每 6 秒刷新</span>
        <Radio.Group aria-label="统计时段" options={overviewRanges} optionType="button" buttonStyle="solid"
          value={trafficRange} onChange={event => setTrafficRange(event.target.value)} />
      </div>
      <div className="stat-grid">{cards.map(({ label, value, unit }) => <Card key={label}>
        <Statistic title={label} value={value ?? '—'} suffix={value != null ? unit : undefined} />
      </Card>)}</div>
      <TrafficCharts trend={trend} />
      <Card title="最近错误" className="after" extra={<Button type="link" onClick={() => go('logs')}>查看请求日志</Button>}>
        <Metrics rows={status?.metrics.filter(row => row.error).slice(0, 8)} emptyText="暂无错误记录" />
      </Card>
    </>;
  } else if (page === 'services') {
    content = <Card extra={<Button type="primary" onClick={() => setEditor({ kind: 'service', value: emptyService })}>新增服务</Button>}>
      <Table rowKey="id" dataSource={config.services} scroll={{ x: 760 }} columns={[
        { title: '服务', dataIndex: 'name', render: (name, row) => <><strong>{name}</strong><div className="muted">{row.id}</div></> },
        { title: 'Origin / 框架', dataIndex: 'origin', render: (origin, row) => <>{origin}<div className="muted">{row.framework === 'litellm-embedded' ? '内置 LiteLLM' : row.framework}</div></> },
        { title: '认证', render: (_, row) => (row as Service & { hasKey?: boolean }).hasKey ? '已配置' : '无密钥' },
        { title: '状态', render: (_, row) => <Tag color={row.enabled ? 'green' : 'default'}>{row.enabled ? '启用' : '停用'}</Tag> },
        { title: '操作', render: (_, row) => <Space wrap>
          <Button size="small" onClick={() => setEditor({ kind: 'service', key: row.id, value: row })}>编辑</Button>
          <Button size="small" onClick={() => attempt(async () => {
            const result = await api('upstream/models', 'POST', { id: row.id });
            Modal.info({ width: 780, title: '模型列表与认证响应', content: <Code value={json(result)} /> });
          })}>检测 / 模型列表</Button>
          <Button size="small" onClick={() => go('lab')}>对话测试</Button>
          <Button size="small" danger onClick={() => remove('service', row.id)}>删除</Button>
        </Space> },
      ]} />
    </Card>;
  } else if (page === 'models') {
    content = <Card extra={<Space><LimitLibrary key={version} config={config} publish={publish} download={download}/>
      <Button type="primary" disabled={!config.services.length}
      onClick={() => setEditor({ kind: 'model', value: { ...emptyModel, service: config.services[0]?.id,
        processingMode: config.services[0]?.framework.startsWith('litellm') ? 'FRAMEWORK' : undefined } })}>新增映射</Button></Space>}>
      <Table rowKey="alias" dataSource={config.models} scroll={{ x: 960 }} columns={[
        { title: '上游模型 ID → 支持模型', render: (_, row) => <>{row.upstream} → <strong>{row.alias}</strong></> },
        { title: '服务', dataIndex: 'service' },
        { title: '协议处理', render: (_, row) => {
          const service = config.services.find(s => s.id === row.service);
          const p = { ...service?.protocol, ...row.protocol };
          const native = p.tools && !['openai','legacy-functions'].includes(p.tools) &&
            row.processingMode !== 'DIRECT' && !service?.framework?.startsWith('litellm');
          if (service?.chatPath.match(/\/embeddings\/?$/)) return '文本向量 · Embeddings';
          return <div>{service?.framework?.startsWith('litellm')?'由 LiteLLM 转换':
            row.processingMode==='DIRECT'||(!row.processingMode&&!row.rules.length&&!Object.keys(p).length)?'直接转发':'由网关处理'}
            {row.shadowAdaptive && <div>同时对比自动识别结果</div>}
            {native && <div><strong>{parserName(p.tools)}</strong>
              <div><Tag>{p.allowToolText ? '允许附带说明文字' : '仅接受工具指令'}</Tag>
              {row.protocol?.allowToolText === undefined && <small>继承</small>}</div></div>}
          </div>;
        } },
        { title: '上下文 / 输出', render: (_, row) => (row.contextWindow ?? '—') + ' / ' + (row.maxOutput ?? '—') },
        { title: '能力配置', render: (_, row) => <Space wrap>{Object.entries(capNames).map(([key, label]) =>
          <Tag key={key}>{label} · {capLabels[row.capabilities[key as keyof Model['capabilities']] ?? 'unverified']}</Tag>)}</Space> },
        { title: '规则 / 检测', render: (_, row) => <>{row.rules.length} 条 · {row.requestParameters?.length ?? 0} 个参数<div className="muted">
          {latest(row.alias) ? new Date(latest(row.alias)!.time).toLocaleString() + ' · v' + latest(row.alias)!.version
            + (latest(row.alias)!.version !== version ? ' · 配置已更新' : '') : '未检测'}</div></> },
        { title: '状态', render: (_, row) => <Tag color={row.enabled ? 'green' : 'default'}>{row.enabled ? '启用' : '停用'}</Tag> },
        { title: '操作', render: (_, row) => <Space>
          <Button size="small" onClick={() => setEditor({ kind: 'model', key: row.alias, value: row })}>编辑</Button>
          <Button size="small" onClick={()=>setHistoryModel(row)}>历史协议诊断</Button>
          <Button size="small" disabled={!row.enabled} onClick={()=>detect(row)}>手动轻量检测</Button>
          <Button size="small" danger onClick={() => remove('model', row.alias)}>删除</Button>
        </Space> },
      ]} />
    </Card>;
  } else if (page === 'rules') {
    content = <Rules key={version} revision={revision} publish={next => attempt(() => publish(next))} attempt={attempt} />;
  } else if (page === 'lab') {
    content = <Lab config={config} apiBaseUrl={tls?.apiBaseUrl ?? baseUrl()} trustFile={trustFile} />;
  } else if (page === 'checks') {
    content = <Checks config={config} version={revision.version} previous={status?.checks ?? []} refresh={refresh} />;
  } else if (page === 'logs') {
    content = <Space direction="vertical" size={16} className="full">
      <RequestCapturePanel apply={applySuggestion} config={config} clients={tls?.clients ?? []} />
      <Card title="协议监控 · 最近 1000 条请求">
        <Table size="small" rowKey="model" scroll={{x:1050}} dataSource={status?.protocol}
          columns={Object.entries({model:'模型',requests:'观测请求',attempts:'原生解析请求',calls:'恢复调用',rate:'请求成功率',
            unknown:'未识别',invalid:'参数失败',truncated:'截断拒绝',p95:'P95 毫秒',leaked:'正文标记',shadow:'影子请求',different:'输出差异',rejected:'候选拒绝',incomplete:'未完成'})
            .map(([dataIndex,title])=>({dataIndex,title,render:(value:unknown)=>value==null?'—':String(value)+(dataIndex==='rate'?'%':'')}))}/>
        <Typography.Text type="secondary">按最终路由统计。耗时为每次原生解析请求累计的协议处理时间。正文标记包含代码示例等线索。</Typography.Text>
      </Card>
      <Card extra={<Button onClick={() => attempt(refresh)}>刷新</Button>}><Metrics rows={status?.metrics} /></Card>
    </Space>;
  } else if (page === 'tls') {
    content = <Certificates status={tls} refresh={refreshTls} api={api} />;
  } else if (page === 'integration') {
    content = <Integration key={json([tls?.apiBaseUrl, tls?.httpPublicPort])} config={config} tls={tls} trustFile={trustFile} refresh={refreshTls} />;
  } else {
    content = <History key={version} revision={revision} attempt={attempt} restored={async () => { await load(); void toast.success('配置已恢复'); }} />;
  }
  return <Layout className="shell">
    {context}{dialogs}
    <Modal width="90%" open={!!historyModel} title="优先诊断最近的捕获报文" footer={null}
      destroyOnHidden onCancel={()=>setHistoryModel(undefined)}>
      {historyModel&&<CaptureHistory config={config} only={historyModel} apply={applySuggestion}/>}
    </Modal>
    <Layout.Sider width={220} breakpoint="lg" collapsedWidth={60} className="sidebar">
      <div className="brand"><div className="brand-mark">G</div><strong>LLM 兼容网关</strong></div>
      <Menu theme="dark" mode="inline" selectedKeys={[page]} onClick={({ key }) => go(key as Page)}
        items={Object.entries(title).map(([key, label]) => ({ key, label }))} />
    </Layout.Sider>
    <Layout>
      <Layout.Header className="top"><span>管理控制台</span><Space wrap>
        <Tag color="green">运行正常</Tag><span className="muted">v1.2.0-rc.1 · 配置 v{version}</span>
        <Button size="small" onClick={() => attempt(async () => { await api('logout', 'POST'); window.dispatchEvent(new Event('gateway-logout')); })}>退出</Button>
      </Space></Layout.Header>
      <Layout.Content className="main">
        <Typography.Title level={2}>{title[page]}</Typography.Title>
        {tls?.certificate?.warning && <Alert showIcon type={tls.certificate.expired ? 'error' : 'warning'} className="after"
          message={tls.certificate.expired ? 'TLS 证书链已过期' : 'TLS 证书链将在 ' + tls.certificate.daysLeft + ' 天内到期'}
          action={<Button size="small" onClick={() => go('tls')}>查看证书</Button>} />}
        {error && <Alert showIcon type="error" message={error} closable onClose={() => setError('')} className="after" />}
        {content}
      </Layout.Content>
    </Layout>
    {editor && <Edit key={editor.kind + (editor.key ?? '')} editor={editor} config={config}
      close={() => setEditor(undefined)} save={(value,presets) => publish(editor.kind === 'service'
        ? { ...config, services: editor.key ? config.services.map(row => row.id === editor.key ? value : row) : [...config.services, value] }
        : { ...config, services:presets?config.services.map(s=>s.id===value.service?{...s,offlineLimits:presets}:s):config.services,
          models: editor.key ? config.models.map(row => row.alias === editor.key ? value : row) : [...config.models, value] })} />}
    {deletion && <DeleteDialog title={'删除 ' + deletion.key} close={() => setDeletion(undefined)}
      dependentModels={deletion.kind === 'service' ? config.models.filter(model => model.service === deletion.key).map(model => model.alias) : []}
      publishDeletion={() => publish(deletion.kind === 'model'
        ? { ...config, models: config.models.filter(model => model.alias !== deletion.key) }
        : { ...config, services: config.services.filter(service => service.id !== deletion.key) })} />}
  </Layout>;
}

function DeleteDialog({ title, dependentModels, close, publishDeletion }: {
  title: string; dependentModels: string[]; close: () => void; publishDeletion: () => Promise<void>;
}) {
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const blocked = dependentModels.length > 0;
  const confirm = async () => {
    setBusy(true);
    setError('');
    try {
      await publishDeletion();
      close();
    } catch (error) {
      setError((error as Error).message);
      setBusy(false);
    }
  };
  return <Modal open title={title} onCancel={() => { if (!busy) close(); }}
    okText="确认删除" cancelText="取消" okButtonProps={{ danger: true }}
    cancelButtonProps={{ disabled: busy }} closable={!busy} confirmLoading={busy}
    footer={blocked ? <Button type="primary" onClick={close}>知道了</Button> : undefined}
    onOk={confirm}>
    {blocked ? <Alert showIcon type="warning" message="该服务仍被模型映射引用"
      description={<>
        <p>请在「模型映射」中将以下模型改用其他服务，或删除对应映射。</p>
        <ul>{dependentModels.map(alias => <li key={alias}>{alias}</li>)}</ul>
      </>} /> : '删除后将发布新的配置版本。'}
    {error && <Alert className="after" showIcon type="error" message={error} />}
  </Modal>;
}

const parserOptions = [
            {value:'openai', label:'OpenAI · 标准工具调用'},
            {value:'legacy-functions', label:'Legacy · function_call'},
            {value:'qwen25', label:'Qwen2.5 · JSON'},
            {value:'qwen-json', label:'通用 <tool_call> JSON · Qwen3 等'},
            {value:'qwen', label:'Qwen Coder / 3.5+ · Function XML'},
            {value:'deepseek-v3', label:'DeepSeek V3 / R1 · JSON 代码块'},
            {value:'deepseek-v31', label:'DeepSeek V3.1 · JSON'},
            {value:'adaptive', label:'V6 · 自适应 JSON / XML / DSML / GLM'},
            {value:'field-auto', label:'现场兼容 · Function XML / JSON / V4 DSML'},
            {value:'deepseek-v4-json', label:'DeepSeek V4 · DSML 或 <tool_call> JSON'},
            {value:'deepseek-v4', label:'DeepSeek V4 · DSML tool_calls'},
            {value:'deepseek-v41', label:'DeepSeek V4.1 · DSML calls'},
            {value:'deepseek', label:'DeepSeek V3.2 · DSML'},
            {value:'glm', label:'GLM · arg_key / arg_value'},
          ];
const parserName = (key?:string) => parserOptions.find(o=>o.value===key)?.label ?? key ?? 'OpenAI · 标准工具调用';
const strategies = [
  {value:'existing',label:'手动设置或沿用服务配置',hint:'已知模型输出格式时，直接选择对应解析器。清空解析器可沿用关联服务设置。'},
  {value:'strict',label:'固定格式，拒绝夹带说明文字',hint:'适合只返回工具指令的模型。工具指令前后有解释文字时会拒绝该次调用。'},
  {value:'adaptive',label:'自动识别工具格式',hint:'同一可信模型会交替输出 JSON、XML 或 DSML 时使用。识别结果会直接用于实际请求。'},
  {value:'shadow',label:'仅对比，不改变当前结果',hint:'先评估自动识别是否可靠。仍用下方解析器返回结果，自动识别只记录差异，不额外请求模型。'},
];
function Edit({ editor, config, close, save }: {
  editor: { kind: 'model' | 'service'; key?: string; value: any }; config: Config;
  close: () => void; save: (value: any,presets?:Preset[]) => Promise<void>;
}) {
  const [form] = Form.useForm();
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const service = editor.kind === 'service';
  const initial = { ...editor.value, apiKey: undefined };
  const protocolFields = { ...initial.protocol };
  function patchProtocol(change: Record<string, unknown>) {
    const value = form.getFieldValue('protocolText')?.trim();
    try {
      const p = value ? JSON.parse(value) : {};
      if (!p || typeof p !== 'object' || Array.isArray(p)) throw Error();
      const text = json({ ...p, ...change });
      form.setFieldValue('protocolText', text === '{}' ? '' : text);
      setError('');
    } catch { setError('请先修正协议适配配置中的 JSON 对象，再调整解析器或正文混排。'); }
  }
  const initialForm = { ...initial, strategy: !service && 'shadowAdaptive' in initial && initial.shadowAdaptive?'shadow':
    initial.protocol?.tools==='adaptive'?'adaptive':initial.protocol?.allowToolText===false && initial.protocol.tools && !['field-auto','deepseek-v4-json'].includes(initial.protocol.tools)?'strict':'existing', parser: initial.protocol?.tools,
    protocolText: Object.keys(protocolFields).length ? json(protocolFields) : '',
    ...(service ? {} : { requestTimeoutMinutes: initial.requestTimeoutMinutes ?? (editor.key ? -1 : 5) }) };
  const serviceId = Form.useWatch('service', form);
  const mode = Form.useWatch('processingMode', form);
  const strategy = Form.useWatch('strategy', form);
  const parser = Form.useWatch('parser', form);
  const raw = Form.useWatch('protocolText', form);
  const linked = config.services.find(item=>item.id===serviceId);
  const upstream=Form.useWatch('upstream',form);
  const [lookup,setLookup]=useState<{id:string;list:ListedModel[];note:string}>();
  const [reading,setReading]=useState(false);
  const [remember,setRemember]=useState(false);
  useEffect(()=>setRemember(false),[serviceId,upstream]);
  const list=lookup?.id===serviceId?lookup?.list:undefined;
  const hint=!service&&linked?recommend(linked,upstream,list):undefined;
  const choices=linked?[...new Set([...(list??[]).map(row=>row.id),...knownModels(linked)])]:[];
  const edited=useRef(new Set<string>());
  const generated=useRef(new Set<string>());
  const managedOutput=useRef<string|undefined>(undefined);
  type Params=NonNullable<Model['requestParameters']>;
  function applyHint(explicit:boolean){
    const use=explicit||!hint?.referenceOnly?hint:undefined;
    for(const k of ['contextWindow','maxOutput'] as const){
      if(!explicit&&edited.current.has(k))continue;
      if(!generated.current.has(k)&&form.getFieldValue(k)!=null)continue;
      if(use?.[k]!=null||generated.current.has(k)){
        form.setFieldValue(k,use?.[k]);
        if(use?.[k]!=null)generated.current.add(k);else generated.current.delete(k);
        edited.current.delete(k);
      }
    }
    if(!explicit&&edited.current.has('budget'))return;
    const params:Params=form.getFieldValue('requestParameters')??[];
    const old=params.find(p=>p&&outputField(p.name));
    if(old&&json(old)!==managedOutput.current)return;
    const keep=params.filter(p=>!p||!outputField(p.name));
    managedOutput.current=undefined;
    if(use?.budget){
      const value=Math.min(use.budget,form.getFieldValue('maxOutput')??Infinity,form.getFieldValue('contextWindow')??Infinity);
      const param:Params[number]={name:use.name==='max_tokens'?'max_tokens':'max_completion_tokens',mode:'default',value};
      managedOutput.current=json(param);
      edited.current.delete('budget');
      form.setFieldValue('requestParameters',[...keep,param]);
    }else if(old)form.setFieldValue('requestParameters',keep);
  }
  useEffect(()=>{
    if(!service&&linked&&(!editor.key||generated.current.size||managedOutput.current))applyHint(false);
  },[serviceId,upstream,list]);
  async function loadModels(){
    if(!linked)return;
    setReading(true);
    try{
      const res=await api<{status:number;data?:{data?:ListedModel[]}}>('upstream/models','POST',{id:linked.id});
      const items=Array.isArray(res.data?.data)?res.data.data.filter(x=>typeof x?.id==='string'&&x.id):[];
      setLookup({id:linked.id,list:items,note:items.length?'已读取 '+items.length+' 个上游模型':'未获取模型列表（HTTP '+res.status+'），可手动输入 ID'});
    }catch(e){setLookup({id:linked.id,list:[],note:(e as Error).message});}
    finally{setReading(false);}
  }
  const lite = linked?.framework==='litellm'||linked?.framework==='litellm-embedded';
  const direct = mode==='DIRECT'&&!lite;
  const blocked = !service && (lite||direct);
  const effective = parser ?? linked?.protocol?.tools ?? 'openai';
  const conflict = blocked && (strategy==='shadow'||(lite ? !!raw?.trim() && raw.trim()!=='{}' :
    !['openai','legacy-functions'].includes(effective)));
  const shadowUnavailable = ['adaptive','legacy-functions'].includes(effective);
  const shadowConflict = !service && strategy==='shadow' && shadowUnavailable;
  const inherited = !parser && linked?.protocol?.tools;
  function clearOverrides() {
    form.setFieldsValue({strategy:'existing',parser:undefined,protocolText:''});
    setError('');
  }
  const used = new Set(config.models.filter(model => model.alias !== editor.key).map(model => model.alias));
  const modelOptions = clineCatalog.modelIds.filter(id => !used.has(id)).map(id => ({ value: id, label: id }));
  if (!service && editor.key && !clineCatalog.modelIds.includes(editor.key)) {
    modelOptions.unshift({ value: editor.key, label: editor.key + '（现有映射）' });
  }
  const field = (name: string, label: string, required = true) => <Form.Item name={name} label={label} rules={[{ required }]}><Input /></Form.Item>;
  const count = (name: string, label: string) => <Form.Item name={name} label={label}><InputNumber min={1} style={{ width: '100%' }} /></Form.Item>;
  return <Modal open title={(editor.key ? '编辑' : '新增') + (service ? '上游服务' : '模型映射')} width={700} onCancel={close}
    onOk={() => form.submit()} okText="验证并发布" cancelText="取消" confirmLoading={busy} okButtonProps={{disabled:!!conflict||shadowConflict}}>
    {error && <Alert type="error" message={error} showIcon />}
    <Form form={form} layout="vertical" initialValues={initialForm} onValuesChange={change => {
      for(const k of ['contextWindow','maxOutput'])if(k in change){
        edited.current.add(k);generated.current.delete(k);
      }
      if('requestParameters' in change && managedOutput.current){
        const rows:Params=form.getFieldValue('requestParameters')??[];
        if(!rows.some(p=>json(p)===managedOutput.current)){
          edited.current.add('budget');managedOutput.current=undefined;
        }
      }
      if (service || !('protocolText' in change)) return;
      try {
        const p = JSON.parse(change.protocolText.trim() || '{}');
        if (p && typeof p === 'object' && !Array.isArray(p)) {
          form.setFieldValue('parser', p.tools);
          if (p.tools === 'adaptive') form.setFieldValue('strategy','adaptive');
          else if (form.getFieldValue('strategy') === 'adaptive' || (form.getFieldValue('strategy') === 'strict' && p.allowToolText !== false)) form.setFieldValue('strategy','existing');
          if (p.tools && !['openai','legacy-functions'].includes(p.tools)) form.setFieldValue('processingMode','CUSTOM');
        }
      } catch { /* Allow incomplete JSON while editing. */ }
    }} onFinish={async ({ protocolText, parser, strategy, ...values }) => {
      setBusy(true); setError('');
      try {
        if(!service){
          for(const key of ['contextWindow','maxOutput'])if(values[key]===null)values[key]=undefined;
        }
        const key = values.clearKey ? '' : values.apiKey || undefined;
        let protocol = protocolText?.trim() ? JSON.parse(protocolText) : undefined;
        if (protocol !== undefined && (!protocol || typeof protocol !== 'object' || Array.isArray(protocol)))
          throw Error('协议适配配置必须是 JSON 对象');
        if (!service && protocol?.tools !== parser) throw Error('工具解析器与 JSON 不一致，请重新选择解析器。');
        if (!service) {
          if(strategy==='adaptive')protocol={...protocol,tools:'adaptive',allowToolText:protocol?.allowToolText??true};
          else if(strategy==='strict')protocol={...protocol,tools:parser??'openai',allowToolText:false};
          else if(parser)protocol={...protocol,tools:parser};
          if(strategy==='shadow')values.shadowAdaptive=true;
          else values.shadowAdaptive=undefined;
        }
        let presets:Preset[]|undefined;
        if (!service&&remember&&linked){
          if(!values.contextWindow)throw Error('记住参数需要填写上下文窗口');
          const param=(values.requestParameters??[] as Params).find((p:Params[number])=>outputField(p.name)&&p.mode==='default');
          if(!embedding(linked)&&param&&!values.maxOutput)throw Error('记住默认预算时请同时填写最大输出');
          try{
            presets=savePreset(linked.offlineLimits??[],{id:values.upstream,contextWindow:values.contextWindow,
              ...(!embedding(linked)?{maxOutput:values.maxOutput,name:param?.name,budget:param?.value}:{})});
          }catch(e){throw Error('不能记住此参数，请检查型号、别名冲突以及默认预算 ≤ 最大输出 ≤ 上下文。');}
        }
        await save(service ? { ...initial, ...values, protocol, origin: normalizeUpstreamUrl(values.origin), apiKey: key }
          : { ...initial, ...values, protocol, displayName: values.displayName?.trim() || undefined },presets);
      } catch (error) { setError((error as Error).message); }
      finally { setBusy(false); }
    }}>
      <Row gutter={16}><Col span={12}>{service ? field('id', '服务 ID') :
        <Form.Item name="upstream" label="上游模型 ID" rules={[{required:true}]}
          extra={<><Button type="link" size="small" disabled={!linked} loading={reading} onClick={loadModels}>读取上游列表</Button>
            {lookup&&lookup.id===serviceId?lookup.note:'可离线输入，读取列表为可选操作'}</>}>
          <AutoComplete aria-label="上游模型 ID" placeholder="输入或选择实际上游模型" options={choices.map(value=>({value,
            label:value+' · '+(list?.some(m=>m.id===value)?'上游列表':linked?.offlineLimits?.some(r=>r.id===value||r.aliases?.includes(value))?'管理员配置':'内置参考')}))}
            filterOption={(input,option)=>String(option?.value).toLowerCase().includes(input.toLowerCase())}/>
        </Form.Item>}</Col>
        <Col span={12}>{service ? field('name', '服务名称') :
          <Form.Item name="alias" label="支持模型" rules={[{ required: true }]} extra="支持输入自定义的网关对外模型 ID。">
            <AutoComplete aria-label="支持模型" options={modelOptions} placeholder="输入或选择网关模型 ID"
              filterOption={(input, option) => String(option?.value).toLowerCase().includes(input.toLowerCase())} />
          </Form.Item>}</Col></Row>
      {service ? <>
        <Form.Item name="origin" label="上游地址" extra="可填服务基础地址或包含前缀的完整对话接口地址。"
          rules={[{ required: true }, { validator: (_, value) => !value || normalizeUpstreamUrl(value)
            ? Promise.resolve() : Promise.reject(new Error('请输入有效的 HTTP(S) 地址')) }]}>
          <Input placeholder="https://model.example.com/compatible-mode" maxLength={2048} />
        </Form.Item>
        <Form.Item name="framework" label="转发引擎 / 推理框架" extra="内置 LiteLLM 使用供应商的 OpenAI 兼容地址和密钥。模型映射填写真实模型 ID，无需添加 openai/ 前缀。"><Select options={['openai', 'litellm-embedded', ...(editor.value.framework === 'litellm' ? ['litellm'] : []), 'vllm', 'sglang', 'ollama', 'xinference', 'lm-studio', 'llama.cpp', 'localai', 'custom'].map(value => ({ value, label: value === 'litellm-embedded' ? '内置 LiteLLM' : value === 'litellm' ? '外接 LiteLLM（旧配置）' : value }))} /></Form.Item>
        <Row gutter={16}><Col span={12}>{field('chatPath', '请求路径（对话或向量）')}</Col><Col span={12}>{field('modelsPath', '模型列表路径')}</Col>
          <Col span={12}>{field('authHeader', '认证请求头')}</Col><Col span={12}>{field('authPrefix', '认证前缀', false)}</Col></Row>
        <Form.Item noStyle dependencies={['origin', 'chatPath', 'modelsPath']}>
          {({ getFieldValue }) => {
            const base = normalizeUpstreamUrl(getFieldValue('origin') ?? '');
            if (!base) return null;
            try {
              const chat = upstreamEndpoint(base, getFieldValue('chatPath')).href;
              const models = upstreamEndpoint(base, getFieldValue('modelsPath')).href;
              return <Descriptions size="small" column={1} className="after" items={[
                { key: 'chat', label: '实际请求地址', children: <Typography.Text copyable>{chat}</Typography.Text> },
                { key: 'models', label: '实际模型列表地址', children: <Typography.Text copyable>{models}</Typography.Text> },
              ]} />;
            } catch { return null; }
          }}
        </Form.Item>
        <Form.Item name="apiKey" label="上游 API Key"><Input.Password autoComplete="new-password" placeholder="留空保留同一服务地址的已有密钥" /></Form.Item>
        <Form.Item name="clearKey" valuePropName="checked"><Checkbox>清除已保存的密钥</Checkbox></Form.Item>
        <Form.Item name="ca" label="上游 CA 或自签服务器证书（PEM）"><Input.TextArea rows={2} /></Form.Item>
        <Row gutter={12}>{Object.entries({ connectMs: '连接建立超时 ms', concurrency: '并发上限' })
          .map(([name, label]) => <Col span={6} key={name}>{count(name, label)}</Col>)}</Row>
      </> : <>
        <Form.Item name="displayName" label="模型显示名称"><Input maxLength={240} placeholder="留空时显示对外模型 ID" /></Form.Item>
        <Form.Item name="service" label="关联服务" rules={[{ required: true }]}><Select onChange={id => {
          const framework = config.services.find(item => item.id === id)?.framework;
          if (framework === 'litellm-embedded' || framework === 'litellm') form.setFieldValue('processingMode', 'FRAMEWORK');
          else if (form.getFieldValue('processingMode') === 'FRAMEWORK') form.setFieldValue('processingMode', undefined);
        }} options={config.services.map(item => ({ value: item.id, label: item.name }))} /></Form.Item>
        <Form.Item name="processingMode" label="协议处理模式" extra={lite?'由关联服务决定。需要网关解析时，请改选直接连接模型的服务。':
          '上游已返回标准工具调用时可直接转发。工具指令出现在回答正文时，请选择由网关处理。'}>
          <Select disabled={lite} allowClear={!lite} placeholder="自动选择（有协议配置或模型规则时由网关处理）" options={lite?
            [{value:'FRAMEWORK',label:'由 LiteLLM 转换（关联服务已指定）'}]:[
            {value:'DIRECT',label:'直接转发标准响应'},
            {value:'CUSTOM',label:'由网关处理工具调用'},
          ]} />
        </Form.Item>
        {blocked && <Alert className="protocol-help" showIcon type={conflict?'warning':'info'}
          message={lite?'此服务由 LiteLLM 处理工具调用':'直接转发时不解析正文中的工具指令'}
          description={conflict?<>{direct && inherited?'关联服务指定了原生解析器，请改用网关处理或更换服务。':
            '当前模型仍有不兼容的协议设置。可恢复原模式，或清除本模型的协议覆盖后再发布。'}
            {!(direct && inherited)&&<Button type="link" onClick={clearOverrides}>清除本模型的协议覆盖</Button>}</>:
            lite?'无需选择解析器。若回答中出现工具代码，请先检查 LiteLLM 上游是否返回标准 tool_calls。':
            '网关不会应用自定义协议规则。如需识别 JSON、XML 等工具指令，请切换到由网关处理。'}/>}
        <Form.Item hidden={blocked} name="strategy" label="协议策略" extra={shadowConflict?
          '当前解析器无法对比。请更换解析器或改用手动设置。':strategies.find(o=>o.value===strategy)?.hint}>
          <Select optionRender={option=><div className="protocol-option"><strong>{option.label}</strong>
            <div>{option.value==='shadow'&&shadowUnavailable?'请先选择可用于对比的解析器，例如 OpenAI 或 Qwen2.5。':option.data.hint}</div></div>}
            virtual={false} listHeight={380} onChange={value=>{
            if(value!=='existing')form.setFieldValue('processingMode','CUSTOM');
            if(value==='existing' && (strategy==='adaptive'||strategy==='strict')){
              const tools = strategy==='adaptive' ? undefined : parser;
              form.setFieldValue('parser',tools);
              patchProtocol({tools,allowToolText:undefined});
            }
            if(value==='adaptive'){
              form.setFieldValue('parser','adaptive');
              patchProtocol({tools:'adaptive',allowToolText:true});
            }
            if(value==='strict'){
              const selected=effective;
              const tools=!selected||['adaptive','field-auto','deepseek-v4-json'].includes(selected)?'openai':selected;
              form.setFieldValue('parser',tools);
              patchProtocol({tools,allowToolText:false});
            }
          }} options={strategies.map(o=>({...o,disabled:o.value==='shadow'&&shadowUnavailable}))}/>
        </Form.Item>
        <Form.Item hidden={blocked||strategy==='adaptive'} name="parser" label="工具解析器"
          extra={strategy==='strict'?'只使用指定格式。选择其他策略后才能恢复混排。':'按实际响应格式选择，清空后沿用关联服务的解析器。'}>
          <Select allowClear={strategy!=='strict'} placeholder="沿用服务设置" onChange={value => {
            if(value==='adaptive')form.setFieldValue('strategy','adaptive');
            else if(form.getFieldValue('strategy')==='adaptive'||(form.getFieldValue('strategy')==='strict'&&['field-auto','deepseek-v4-json'].includes(value)))form.setFieldValue('strategy','existing');
            patchProtocol({tools:value});
            if (value && !['openai','legacy-functions'].includes(value)) form.setFieldValue('processingMode', 'CUSTOM');
          }} options={parserOptions.map(o=>({...o,disabled:(strategy==='shadow'&&['adaptive','legacy-functions'].includes(o.value))||
            (strategy==='strict'&&['adaptive','field-auto','deepseek-v4-json'].includes(o.value))}))} />
        </Form.Item>
        {!blocked && <div className="protocol-help" role="status">
          <strong>发布后</strong>　{!mode&&!initial.rules?.length&&!raw?.trim()&&!Object.keys(linked?.protocol??{}).length?
            '直接转发标准响应':<>使用 {parserName(effective)}（{parser?'本模型设置':inherited?'继承关联服务':'网关默认'}）</>}
          {strategy==='shadow'&&'。自动识别仅用于对比'}
          {strategy==='adaptive'&&'。请只对来源可信的模型启用'}
        </div>}
        {upstream&&<Alert style={{marginBottom:16}} showIcon type={hint?.referenceOnly?'warning':'info'}
          message={hint?'参数来源 · '+hint.source:'暂无匹配的参数建议，可手动填写并记住本服务的参数'}
          description={hint&&<>
            {[hint.contextWindow&&'上下文 '+hint.contextWindow,hint.maxOutput&&'最大输出 '+hint.maxOutput,
              hint.budget&&'缺失时补充 '+hint.name+' = '+hint.budget].filter(Boolean).join('　')}
            <br/>{hint.referenceOnly?'仅供参考，请核对实际部署上限后再填写。':editor.key?'编辑时保留已有配置。':'新建时自动填写，手动修改优先。'}
            <Button size="small" type="link" onClick={()=>applyHint(true)}>补齐空白项</Button>
          </>}/>}
        <Row gutter={16}><Col span={12}>{count('contextWindow', '上下文窗口')}</Col><Col span={12}>{count('maxOutput', '最大输出 Token')}</Col></Row>
        <RequestParameters />
        <Form.Item extra="随映射一起发布。仅保存当前服务和上游 ID 的上下文、最大输出和缺失时补充的输出预算。再次保存将替换该条建议。">
          <Checkbox checked={remember} onChange={e=>setRemember(e.target.checked)}>记住参数，供此服务离线使用</Checkbox>
        </Form.Item>
        <Form.Item name="requestTimeoutMinutes" label="请求总时限（分钟）"
          extra="填写 -1 表示 Gateway 不设置总时限。调用方取消、连接保护和任务预算仍生效。"
          rules={[{ required: true }, { validator: (_, value) => Number.isInteger(value) && (value === -1 || value >= 1 && value <= 35_791)
            ? Promise.resolve() : Promise.reject(new Error('填写 -1 或 1–35791 的整数')) }]}>
          <InputNumber min={-1} max={35_791} precision={0} />
        </Form.Item>
        <Row gutter={12}>{Object.entries(capNames).map(([name, label]) => <Col span={6} key={name}>
          <Form.Item name={['capabilities', name]} label={label}><Select options={Object.entries(capLabels).map(([value, label]) => ({ value, label }))} /></Form.Item>
        </Col>)}</Row>
      </>}
      {!service && !blocked && <Form.Item noStyle shouldUpdate>{() => {
        let p;
        try { p = JSON.parse(form.getFieldValue('protocolText')?.trim() || '{}'); } catch { return null; }
        const inherited = config.services.find(s => s.id === form.getFieldValue('service'))?.protocol;
        if (['openai','legacy-functions'].includes(effective)) return null;
        return <Form.Item label="工具指令前后能否带说明文字" extra="例如模型先说“我来读取表格”，再给出工具指令。仅对可信模型允许这种格式。">
          <Select aria-label="正文混排" value={p?.allowToolText === undefined ? 'inherit' : p.allowToolText ? 'on' : 'off'}
            disabled={form.getFieldValue('strategy') === 'strict'}
            onChange={v => patchProtocol({allowToolText:v === 'inherit' ? undefined : v === 'on'})}
            options={[{value:'inherit',label:'继承服务配置（'+(inherited?.allowToolText?'开启':'关闭')+'）'},
              {value:'on',label:'允许附带说明文字'},{value:'off',label:'只接受工具指令'}]}/>
        </Form.Item>;
      }}</Form.Item>}
      <Form.Item hidden={blocked} name="protocolText" label="协议适配配置"
        extra={service ? '服务默认值，模型可覆盖。支持 tools、reasoning、images、usage、usageEvent 和 doneEvent。' : '模型覆盖值，与工具解析器和正文混排同步。删除字段将继承服务配置。'}>
        <Input.TextArea rows={3} placeholder={'{"tools":"legacy-functions","reasoning":"reasoning-field"}'} />
      </Form.Item>
      <Form.Item name="enabled" valuePropName="checked"><Checkbox>启用</Checkbox></Form.Item>
    </Form>
  </Modal>;
}

function ModelSelect({ config, value, change, disabled }: { config: Config; value: string; change: (value: string) => void; disabled?: boolean }) {
  return <Select aria-label="模型映射" value={value || undefined} placeholder="选择模型映射" disabled={disabled} showSearch onChange={change} style={{ minWidth: 220 }}
    options={config.models.map(model => ({ value: model.alias,
      label: model.displayName ? model.displayName + ' · ' + model.alias : model.alias }))} />;
}
function Rules({ revision, publish, attempt }: { revision: Revision; publish: (next: Config) => Promise<void>;
  attempt: (fn: () => Promise<void>) => Promise<void> }) {
  const { config, version } = revision;
  const [alias, setAlias] = useState(config.models[0]?.alias ?? '');
  const model = config.models.find(item => item.alias === alias);
  const [profile, setProfile] = useState<Profile | 'shared'>('shared');
  const [raw, setRaw] = useState(json(model?.rules ?? []));
  const [input, setInput] = useState(json(sample(alias)));
  const [stage, setStage] = useState<Rule['stage']>('request');
  const [result, setResult] = useState<unknown>();
  const rules = (() => { try { const data = JSON.parse(raw); return Array.isArray(data) ? data : null; } catch { return null; } })();
  const listedRules = (item?: Model, selected = profile) => selected === 'shared' ? item?.rules ?? [] : item?.profileRules[selected] ?? [];
  const next = () => ({ ...config, models: config.models.map(item => item.alias === alias
    ? profile === 'shared' ? { ...item, rules: JSON.parse(raw) }
      : { ...item, profileRules: { ...item.profileRules, [profile]: JSON.parse(raw) } }
    : item) });
  const changeRule = (index: number, value: Record<string, unknown>) => setRaw(json(rules!.map((item, pos) => pos === index ? value : item)));
  return <Space direction="vertical" size={16} className="full">
    <Card><Space wrap><ModelSelect config={config} value={alias} change={value => {
      setAlias(value); setRaw(json(listedRules(config.models.find(item => item.alias === value)))); setInput(json(sample(value))); setResult(undefined);
    }} />
      <Select aria-label="规则 Profile" value={profile} options={[{ value: 'shared', label: '所有客户端共用' }, ...profileOptions]}
        onChange={value => { setProfile(value); setRaw(json(listedRules(model, value))); setResult(undefined); }} />
      <Button disabled={!model} onClick={() => attempt(async () => { await api('validate', 'POST', { version, config: next() });
        Modal.success({ title: '规则结构验证通过' }); })}>验证草稿</Button>
      <Button type="primary" disabled={!model} onClick={() => attempt(async () => publish(next()))}>发布规则</Button>
    </Space></Card>
    <Card><Tabs items={[
      { key: 'visual', label: '表单编辑', children: rules && rules.every(item => item && typeof item === 'object' && !Array.isArray(item)) ? <>
        {rules.map((rule: Record<string, unknown>, index: number) => <div className="rule-row" key={index}>
          <Select aria-label="规则阶段" value={rule.stage} options={['request', 'response', 'headers', 'sse'].map(value => ({ value }))}
            onChange={stage => changeRule(index, { ...rule, stage })} />
          <Select aria-label="规则操作" value={rule.op} options={['set', 'default', 'delete', 'rename', 'cast', 'map', 'clamp'].map(value => ({ value }))}
            onChange={op => changeRule(index, { stage: rule.stage, path: rule.path, op,
              ...({ set: { value: null }, default: { value: null }, rename: { to: '' }, cast: { type: 'string' },
                map: { values: {} }, clamp: { min: 0, max: 1 } } as Record<string, object>)[String(op)] })} />
          <Input aria-label="字段路径" placeholder="字段路径" value={String(rule.path ?? '')} onChange={e => changeRule(index, { ...rule, path: e.target.value })} />
          <Input key={String(rule.op)} aria-label="规则参数 JSON" placeholder="参数 JSON" defaultValue={JSON.stringify(Object.fromEntries(Object.entries(rule).filter(([key]) => !['stage', 'op', 'path'].includes(key))))}
            onBlur={e => { try {
              const extra = JSON.parse(e.target.value);
              if (!extra || typeof extra !== 'object' || Array.isArray(extra)) throw new Error();
              changeRule(index, { ...extra, stage: rule.stage, op: rule.op, path: rule.path });
            } catch { Modal.error({ title: '规则参数需要一个 JSON 对象' }); } }} />
          <Button aria-label="上移规则" disabled={!index} onClick={() => {
            const copy = [...rules]; [copy[index - 1], copy[index]] = [copy[index], copy[index - 1]]; setRaw(json(copy));
          }}>↑</Button>
          <Button danger onClick={() => setRaw(json(rules.filter((_, pos) => pos !== index)))}>删除</Button>
        </div>)}
        <Button disabled={!model} onClick={() => setRaw(json([...rules, { stage: 'request', op: 'delete', path: '' }]))}>添加规则</Button>
      </> : <Alert type="warning" message="JSON 编辑中的规则必须是对象数组" /> },
      { key: 'json', label: 'JSON 编辑', children: <Input.TextArea aria-label="规则 JSON" className="mono" rows={12} value={raw} onChange={event => setRaw(event.target.value)} /> },
      { key: 'diff', label: '发布差异', children: <Diff before={listedRules(model)} after={rules} /> },
    ]} /></Card>
    <Card title="用样本测试规则" extra={<Space>
      <Select aria-label="预览阶段" value={stage} options={['request', 'response', 'headers', 'sse'].map(value => ({ value }))}
        onChange={value => { setStage(value); setInput(json(value === 'request' ? sample(alias) : {})); }} />
      <Button disabled={!model} onClick={() => attempt(async () => setResult(await api('preview', 'POST', {
        alias, profile: profile === 'shared' ? 'generic' : profile, body: JSON.parse(input), stage, config: next(),
      })))}>执行预览</Button>
    </Space>}>
      <Row gutter={16}><Col xs={24} xl={12}><Input.TextArea aria-label="预览样本 JSON" className="mono" rows={8} value={input} onChange={e => setInput(e.target.value)} /></Col>
        <Col xs={24} xl={12}>{result !== undefined && <Code value={json(result)} />}</Col></Row>
    </Card>
  </Space>;
}

function Lab({ config, apiBaseUrl, trustFile }: { config: Config; apiBaseUrl: string; trustFile?: string }) {
  const [mode, setMode] = useState('gateway');
  const [profile, setProfile] = useState<Profile>('generic');
  const [alias, setAlias] = useState(config.models[0]?.alias ?? '');
  const [service, setService] = useState(config.models[0]?.service ?? config.services[0]?.id ?? '');
  const [raw, setRaw] = useState(json(sample(alias)));
  const [requestHeaders, setHeaders] = useState('{}');
  const [path, setPath] = useState('/v1/chat/completions');
  const [error, setError] = useState('');
  const [busy, setBusy] = useState(false);
  const [records, setRecords] = useState<{ gateway: Trace[]; direct: Trace[] }>({ gateway: [], direct: [] });
  const abort = useRef<AbortController | null>(null);
  useEffect(() => () => abort.current?.abort(), []);
  const direct = mode === 'direct';
  const model = config.models.find(item => item.alias === alias);
  const selected = config.services.find(item => item.id === service);
  const current = direct ? records.direct : records.gateway;
  const state = current.findLast(record => record.stage === 'result');
  const accepted = current.find(record=>record.stage==='accepted');
  const transport = current.find(record => record.stage === 'transport');
  const compatibility = current.findLast(record => record.stage === 'compatibility');
  const first = current.find(record => record.stage === 'upstream_response');
  const other = (direct ? records.gateway : records.direct).find(row => row.stage === 'upstream_response');
  const bodyAt = (key: string) => current.find(row => row.stage === key)?.value;
  const format = (record: Trace) => json(record.value);
  const run = async () => {
    if(abort.current) return;
    let extra,body;
    try { extra=JSON.parse(requestHeaders); } catch {setError('附加请求头 JSON 格式错误');return;}
    try { body=JSON.parse(raw); } catch {setError('请求 JSON 格式错误');return;}
    // randomUUID requires a secure context. Keep HTTP-only isolated deployments working.
    const attempt=crypto.randomUUID?.() ?? 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g,letter=>{
      const byte=crypto.getRandomValues(new Uint8Array(1))[0];
      return (letter==='x'?byte&15:(byte&3)|8).toString(16);
    });
    setError(''); setBusy(true); setRecords(old => ({ ...old, [mode]: [] }));
    const controller = new AbortController();
    abort.current = controller;
    try {
      await stream('lab', { alias, service, direct, path, profile, headers: extra, body },
        controller.signal, trace => setRecords(old => {
          const rows: Trace[] = old[direct ? 'direct' : 'gateway'];
          if (rows.length >= 500 && !['result', 'compatibility'].includes(trace.stage)) return old;
          return { ...old, [mode]: [...rows, trace] };
        }),attempt);
    } catch (error) {
      const detail=error instanceof StreamInterrupted && !controller.signal.aborted?
        '。'+await labStatus(attempt,controller.signal)+' 请先核对请求日志，系统未自动重发。':'';
      setError(controller.signal.aborted ? '请求已取消' : (error as Error).message+detail);
    }
    finally { if (abort.current === controller) abort.current = null; setBusy(false); }
  };
  const setModel = (value: string) => {
    const next = config.models.find(item => item.alias === value)!;
    setAlias(value); setService(next.service);
    if (direct) setPath(config.services.find(item => item.id === next.service)?.chatPath ?? '/v1/chat/completions');
    setRaw(json(sample(direct ? next.upstream : next.alias)));
  };
  const curl = () => {
    try {
      const endpoint = direct && selected ? upstreamEndpoint(selected.origin, path).href : apiBaseUrl.replace(/\/v1$/, '') + path;
      const auth = direct ? selected?.authHeader ?? 'authorization' : 'Authorization';
      const prefix = direct ? selected?.authPrefix ?? '' : 'Bearer ';
      const quote = (str: string) => "'" + str.replace(/'/g, "'\"'\"'") + "'";
      const custom = Object.entries(JSON.parse(requestHeaders) as Record<string, string>).map(([key, value]) => {
        return ' -H ' + quote(key + ': ' + (/auth|key|cookie|secret|token/i.test(key) ? '<HEADER_VALUE>' : value));
      }).join('');
      Modal.info({ title: 'curl 命令', width: 850, content: <Code value={
        'curl -N ' + (direct && selected?.ca ? '--cacert upstream-trust.crt ' : !direct && trustFile ? '--cacert ' + trustFile + ' ' : '')
        + quote(endpoint) + ' -H "Content-Type: application/json" -H "'
        + auth + ': ' + prefix.replace(/[^a-z0-9 _-]/gi, '') + (direct ? '$UPSTREAM_API_KEY' : '$GATEWAY_API_KEY')
        + '"' + custom + ' --data-binary @request.json\n\n# request.json\n' + json(JSON.parse(raw))} /> });
    } catch (error) { setError((error as Error).message); }
  };
  const importReplay = async (file: File) => {
    try {
      if (file.size > 8_388_608) throw new Error('请求样本超过 8 MiB');
      const capture = JSON.parse(await file.text());
      const body = typeof capture.body === 'string' ? JSON.parse(capture.body) : capture.body ?? capture;
      if (!Array.isArray(body?.messages)) throw new Error('请求样本缺少 messages 数组');
      const mapped = config.models.find(item => item.alias === body.model);
      if (!direct && mapped) setModel(mapped.alias);
      setRaw(json({ ...body, model: direct ? body.model : mapped?.alias ?? alias }));
      const forbidden = /auth|api[-_]?key|secret|token|cookie|password|^host$|^content-|^accept$|^connection$|^x-gateway-/i;
      setHeaders(json(Object.fromEntries(Object.entries(capture.headers ?? {}).filter(([key, value]) => !forbidden.test(key) && typeof value === 'string'))));
      if (capture.profile && Object.hasOwn(profileNames, capture.profile)) setProfile(capture.profile);
      setError('');
    } catch (error) { setError((error as Error).message); }
  };
  return <Space direction="vertical" size={16} className="full">
    <Card>
      <Space wrap>
        <Select aria-label="调用方式" value={mode} disabled={busy} options={[{ value: 'gateway', label: '通过网关' }, { value: 'direct', label: '直连上游' }]} onChange={value => {
          setMode(value); setPath(value === 'direct' ? selected?.chatPath ?? '/v1/chat/completions' : '/v1/chat/completions');
          try { const data = JSON.parse(raw); setRaw(json({ ...data, model: value === 'direct' ? model?.upstream ?? data.model : alias })); } catch {}
        }} />
        <Tag>OpenAI Chat Completions</Tag>
        <Select aria-label="客户端 Profile" value={profile} options={profileOptions} onChange={setProfile} disabled={direct || busy} />
        <ModelSelect config={config} value={alias} change={setModel} />
        {direct && <Select aria-label="上游服务" value={service || undefined} placeholder="选择上游" onChange={value => {
          setService(value); setPath(config.services.find(item => item.id === value)?.chatPath ?? '/v1/chat/completions');
        }} options={config.services.map(item => ({ value: item.id, label: item.name }))} />}
        <Select aria-label="测试模板" placeholder="加载测试模板" options={[
          ['chat', '普通对话'], ['stream', 'SSE 流式'], ['tool', '工具调用'], ['multi', '多轮对话'], ['reasoning', 'Reasoning'], ['params', '参数兼容性'],
        ].map(([value, label]) => ({ value, label }))} onChange={value => setRaw(json(sample(direct ? model?.upstream : alias, value === 'stream', value)))} />
      </Space>
      <Row gutter={16} className="after"><Col xs={24} lg={12}><label htmlFor="labpath">请求地址</label><Input id="labpath" addonBefore={direct ? selected?.origin : apiBaseUrl.replace(/\/v1$/, '')}
        value={path} onChange={e => setPath(e.target.value)} /></Col>
        <Col xs={24} lg={12}><label htmlFor="labheaders">附加请求头 JSON</label><Input.TextArea id="labheaders" className="mono" autoSize value={requestHeaders} onChange={e => setHeaders(e.target.value)} /></Col></Row>
      <div className="after"><label htmlFor="labbody">请求 JSON</label><Input.TextArea id="labbody" className="mono" rows={9} value={raw} onChange={e => setRaw(e.target.value)} /></div>
      <Space wrap className="after"><Button type="primary" onClick={() => void run()} disabled={busy || (!direct && !alias) || (direct && !service)}>发送请求</Button>
        <Button disabled={!busy} onClick={() => abort.current?.abort()}>取消</Button><Button onClick={curl}>生成 curl</Button>
        <label className="file"><span>导入脱敏请求</span><input type="file" aria-label="导入脱敏请求" accept=".json,application/json"
          onChange={event => { const file = event.target.files?.[0]; if (file) void importReplay(file); event.target.value = ''; }} /></label>
        <Button onClick={() => { try { setRaw(json(JSON.parse(raw))); } catch { setError('请求 JSON 无效'); } }}>格式化</Button>
      </Space>
    </Card>
    {busy && <Alert type="info" message={labSteps[current.at(-1)?.stage??'']??'正在连接管理端'} showIcon />}
    {error && <Alert type="warning" message={error} showIcon />}
    {accepted && <Typography.Text copyable={{text:accepted.value.requestId}}>管理请求 ID {accepted.value.requestId}</Typography.Text>}
    {state && <Alert showIcon type={state.value.status >= 400 ? 'error' : 'success'}
      message={'HTTP ' + state.value.status + ' · 总耗时 ' + state.ms + ' ms' + (first ? ' · 首个响应 ' + first.ms + ' ms' : '')}
      description={[state.value.error?.message,state.value.error?.code,transport?.value.gatewayRequestId&&'网关请求 ID '+transport.value.gatewayRequestId].filter(Boolean).join(' · ')} />}
    {(transport || compatibility) && <Row gutter={[16, 16]}>
      {transport && <Col xs={24} xl={12}><Card title="HTTPS 连接及认证"><Code value={json(transport.value)} /></Card></Col>}
      {compatibility && <Col xs={24} xl={12}><Card title="客户端协议兼容性">{compatibility.value?.nativeToolRequest === false && <Alert type="info" message="本次请求未携带工具，仅验证普通对话。请在请求日志中选择实际工具请求进行离线诊断。" />}<Code value={json(compatibility.value)} /></Card></Col>}
    </Row>}
    <Row gutter={[16, 16]}>{Object.entries(stages).map(([key, label]) => <Col xs={24} xl={12} key={key}><Card title={label}>
      {current.filter(record => record.stage === key).length ? <Code value={current.filter(record => record.stage === key)
        .map(record => '[' + record.ms + ' ms] ' + format(record)).join('\n\n')} /> : <Typography.Text type="secondary">等待数据</Typography.Text>}
    </Card></Col>)}</Row>
    {bodyAt('upstream_request') && <Card title="请求字段差异"><Diff before={bodyAt('client')} after={bodyAt('upstream_request').body} /></Card>}
    {bodyAt('upstream_response') && bodyAt('gateway') && <Card title="响应字段差异">
      <Diff before={payload(bodyAt('upstream_response'))} after={payload(bodyAt('gateway'))} />
    </Card>}
    {first && other && <Card title="直连与网关响应对照"><Diff before={payload(direct ? first.value : other.value)} after={payload(direct ? other.value : first.value)} /></Card>}
  </Space>;
}

function payload(value: any) {
  const raw = value?.body ?? value?.event;
  if (typeof raw === 'string') { try { return JSON.parse(raw); } catch {} }
  return raw;
}

function Checks({ config, previous, refresh, version }: { config: Config; previous: Check[]; refresh: () => Promise<void>; version:number }) {
  const services=config.services.filter(s=>s.enabled&&!/\/embeddings\/?$/.test(s.chatPath));
  const models=config.models.filter(m=>m.enabled&&services.some(s=>s.id===m.service));
  const options=models.map(m=>({value:m.alias,label:[m.displayName,m.alias].filter((x,i,a)=>x&&a.indexOf(x)===i).join(' · ')+' / '+(services.find(s=>s.id===m.service)?.name||m.service)}));
  const [alias,setAlias]=useState(models[0]?.alias??'');
  const [baseline,setBaseline]=useState<string>();
  const [profile,setProfile]=useState<Profile>('generic');
  const [runs,setRuns]=useState<Check[]>([]);
  const [active,setActive]=useState('');
  const [progress,setProgress]=useState('');
  const [error,setError]=useState('');
  const [confirm,setConfirm]=useState(false);
  const controller=useRef<AbortController|null>(null);
  useEffect(()=>()=>controller.current?.abort(),[]);
  const busy=!!active;
  const ids=baseline?[alias,baseline]:[alias];
  const valid=ids.every(id=>options.some(o=>o.value===id))&&alias!==baseline;
  const reports=ids.map(id=>runs.find(r=>r.model===id)??previous.find(r=>r.model===id&&(r.profile??'generic')===profile));
  const report=reports[0]?.findings??[];
  const tests=[...new Set(reports.flatMap(r=>r?.findings.map(f=>f.test)??[]))];
  const rows=tests.map(test=>({test,items:reports.map(r=>r?.findings.find(f=>f.test===test))}));
  const comparable=reports.every(r=>r?.time&&r.version===version);
  const reset=()=>{setError('');setRuns([]);setProgress('');};
  const run=async()=>{
    if(controller.current||!valid)return;
    reset();setConfirm(false);
    const ctrl=new AbortController();
    controller.current=ctrl;
    const current=ids.map(model=>({model,version,profile,time:'',findings:[] as Finding[]}));
    const update=()=>setRuns(current.map(r=>({...r,findings:[...r.findings]})));
    update();
    let index=0;
    try {
      for(const entry of current){
        ctrl.signal.throwIfAborted();
        index++;
        setActive(entry.model);setProgress('正在连接管理接口');
        await stream('check',{alias:entry.model,profile,events:true,version},ctrl.signal,row=>{
          if(row.stage==='error')throw new Error(row.value.reason);
          if(row.stage==='accepted')setProgress('网关已受理，等待上游响应');
          if(row.stage==='heartbeat')setProgress('检测中，已等待 '+Math.round(row.ms/1000)+' 秒');
          if(row.stage==='finding'){entry.findings.push(row.value);setProgress('已检查 '+entry.findings.length+' 项 · '+row.value.test);update();}
          if(row.stage==='result'){
            if(row.value.count!==entry.findings.length)throw new StreamInterrupted('返回项数不完整');
            entry.time=row.value.time;update();
          }
        });
      }
      await refresh().catch(()=>setError('体检已完成，历史列表刷新失败，请刷新页面。'));
    } catch(e){
      setError((current[index-1]?.model??'')+' · '+(ctrl.signal.aborted?'已取消':(e as Error).message)+
        (!ctrl.signal.aborted&&e instanceof StreamInterrupted?'。管理连接异常，请检查登录状态、网关与代理日志。无法据此判断模型兼容性。':'')+
        (index<ids.length?' 后续模型未发起检测。':''));
    } finally {controller.current=null;setActive('');}
  };
  const summary=(r?:Check)=>r?.time?'v'+r.version+' · '+new Date(r.time).toLocaleString()+' · 通过 '+r.findings.filter(f=>f.status==='PASS').length+'/'+r.findings.length:
    r?.model===active?'正在检测':r?.findings.length?'未完成':'暂无本次结果';
  const statusTag=(status:string)=><Tag color={{ PASS:'green',FAIL:'red',WARNING:'orange',UNSUPPORTED:'gold' }[String(status)]}>{status}</Tag>;
  const exportReport=()=>{
    const clean=reports.map(r=>r&&({...r,complete:!!r.time,findings:r.findings.map(({evidence,...f})=>f)}));
    download('gateway-check.json',baseline?{profile,version,comparable,reports:clean}:{alias,profile,version:reports[0]?.version,time:reports[0]?.time,complete:!!reports[0]?.time,results:clean[0]?.findings});
  };
  return <Space direction="vertical" size={16} className="full">
    <Card>
      <Form layout="vertical"><Row gutter={16}>
        <Col xs={24} lg={9}><Form.Item label="待测模型"><Select aria-label="待测模型" showSearch optionFilterProp="label" options={options} value={alias||undefined} disabled={busy}
          onChange={id=>{reset();setAlias(id);if(id===baseline)setBaseline(undefined);}} /></Form.Item></Col>
        <Col xs={24} lg={9}><Form.Item label="对照模型（可选）"><Select aria-label="对照模型" showSearch optionFilterProp="label" allowClear placeholder="选择云端标准模型或本地私有模型"
          options={options.filter(o=>o.value!==alias)} value={baseline} disabled={busy} onChange={id=>{reset();setBaseline(id);}}/></Form.Item></Col>
        <Col xs={24} lg={6}><Form.Item label="统一兼容配置"><Select aria-label="兼容配置" value={profile} disabled={busy} options={profileOptions} onChange={v=>{reset();setProfile(v);}}/></Form.Item></Col>
      </Row></Form>
      <Space wrap>
        <Button type="primary" disabled={!valid||busy} onClick={()=>setConfirm(true)}>{busy?'检测中':baseline?'运行对比':'运行体检'}</Button>
        <Button disabled={!busy} onClick={()=>controller.current?.abort()}>取消</Button>
        <Button disabled={!tests.length||busy} onClick={exportReport}>导出报告</Button>
        <Typography.Text type="secondary">选择模型可查看已有结果。运行时使用固定测试内容，按各自网关映射依次检测，不发送客户会话。</Typography.Text>
      </Space>
      <Modal open={confirm} title="确认运行兼容性检测" onCancel={()=>setConfirm(false)} onOk={run} okText="开始检测" cancelText="取消">
        <p>{ids.join(' → ')}</p>每个模型会收到多次真实请求，可能产生费用。仅查看历史结果无需调用模型。
      </Modal>
    </Card>
    {busy&&<Alert type="info" showIcon message={active+' · '+progress}/>}
    {error&&<Alert message={error} type="warning" showIcon/>}
    {!busy&&tests.length>0&&!comparable&&<Alert type="warning" showIcon message="结果缺失、未完成或与当前配置版本不同，仅供参考。"/>}
    {baseline?<Card title="逐项对比" extra={comparable?'结果不同 '+rows.filter(r=>r.items[0]?.status!==r.items[1]?.status).length+' 项':undefined}>
      <Table rowKey="test" pagination={false} dataSource={rows} scroll={{x:820}} locale={{emptyText:'暂无相同兼容配置的体检结果'}}
        expandable={{rowExpandable:r=>r.items.some(f=>!!f?.evidence?.length),expandedRowRender:r=><Row gutter={12}>{ids.map((id,i)=><Col span={12} key={id}>{id}<Code value={json(r.items[i]?.evidence??[])}/></Col>)}</Row>}}
        columns={[{title:'检测项',dataIndex:'test',width:190},...ids.map((id,i)=>({key:id,title:<>{id}<br/><Typography.Text type="secondary">{summary(reports[i])}</Typography.Text></>,
          render:(_:unknown,r:typeof rows[number])=>{
            const f=r.items[i];
            return f?<>{statusTag(f.status)}{f.httpStatus&&'HTTP '+f.httpStatus}<div>{f.reason}</div>{f.status!=='PASS'&&<Typography.Text type="secondary">{f.suggestion}</Typography.Text>}</>:'未检测';
          }}))]}/>
    </Card>:<Card title={'检测明细 · '+summary(reports[0])}><Table rowKey="test" dataSource={report} pagination={false} locale={{emptyText:'尚无体检结果'}} expandable={{
      rowExpandable: item => Boolean(item.evidence?.length), expandedRowRender: item => <Code value={json(item.evidence)} />,
    }} columns={[
      { title: '检测项', dataIndex: 'test' }, { title: '结果', dataIndex: 'status', render: statusTag },
      { title: 'HTTP', dataIndex: 'httpStatus' }, { title: '原因', dataIndex: 'reason' },
      { title: '建议', dataIndex: 'suggestion' }, { title: '本地影响', dataIndex: 'clineImpact' },
    ]} /></Card>}
    {previous.length > 0 && <Card title="模型检测对比"><Table rowKey="model" dataSource={previous} columns={[
      { title: '模型', dataIndex: 'model' }, { title: '配置版本', dataIndex: 'version' }, { title: '兼容配置', dataIndex: 'profile' },
      ...['PASS', 'FAIL', 'WARNING', 'UNSUPPORTED', 'UNVERIFIED'].map(status => ({
        title: status, render: (_: unknown, row: Check) => row.findings.filter(item => item.status === status).length,
      })),
    ]} /></Card>}
  </Space>;
}
type CaptureStatus = {
  rows?:{id:string;alias:string;clientId:string;capturedAt:string;expiresAt:number;result?:{status?:number;elapsedMs?:number};exportable:boolean}[];
  exportable?:boolean;
  state: 'idle' | 'armed' | 'captured';
  alias?: string;
  clientId?: string;
  expiresAt?: number;
  evidence?: {
    gatewayRequestId: string; requestId?: string; taskId?: string; sessionId?: string; attemptId?: string; capturedAt: string;
    inbound: { body: unknown; truncated: boolean };
    forwarded?: { origin: string; path: string; body: unknown; truncated: boolean };
    result?: { status?: number; upstreamStatus?: number; error?: string; elapsedMs: number };
  };
};

function RequestCapturePanel({ config, clients,apply }: {apply:React.ComponentProps<typeof CaptureHistory>['apply']; config: Config; clients: TlsStatus['clients'] }) {
  const [tab,setTab]=useState('history');
  const [selected,setSelected]=useState<string>();
  const [page,setPage]=useState(1);
  const [size,setSize]=useState(5);
  const [alias, setAlias] = useState('');
  const [clientId, setClientId] = useState<string>();
  const [status, setStatus] = useState<CaptureStatus>({ state: 'idle' });
  const [busy, setBusy] = useState(false);
  const [error, setError] = useState('');
  const operation = useRef(0);
  const pending = useRef(false);
  useEffect(() => {
    if(tab!=='preview'){
      setStatus({state:'idle'});
      return;
    }
    let visible = true;
    let loading=false;
    const load = async () => {
      if (pending.current||loading) return;
      loading=true;
      const sequence = operation.current;
      try {
        const value = await api<CaptureStatus>('request-capture'+(selected?'?id='+selected:''));
        if(visible&&sequence===operation.current){
          setStatus(value);
          if(selected&&!value.evidence)setSelected(undefined);
          setPage(p=>Math.min(p,Math.max(1,Math.ceil((value.rows?.length??0)/size))));
        }
      } catch (error) {
        if (visible && sequence === operation.current) setError((error as Error).message);
      } finally {loading=false;}
    };
    void load();
    const timer = setInterval(load, 2000);
    return () => { visible = false; clearInterval(timer); };
  }, [tab,selected,size]);
  async function change(method: 'POST' | 'DELETE') {
    operation.current++;
    pending.current = true;
    setError('');
    setBusy(true);
    try {
      setSelected(undefined);setPage(1);
      setStatus(await api<CaptureStatus>('request-capture', method, method === 'POST' ? { alias, clientId } : undefined));
    } catch (error) { setError((error as Error).message); }
    finally { pending.current = false; setBusy(false); }
  }
  const evidence = selected&&status.evidence?.gatewayRequestId!==selected?undefined:status.evidence;
  const preview=<Space direction="vertical" className="full" size={14}>
      <Typography.Text type="secondary">每次捕获两分钟内下一条匹配请求。正文、图片、工具实参和密钥已遮蔽。每条仅在本会话保留五分钟，最多 50 条。</Typography.Text>
      <Space wrap>
        <ModelSelect config={config} value={alias} change={value => { setAlias(value); setClientId(undefined); }} disabled={busy} />
        <Select aria-label="客户端" value={clientId} allowClear placeholder="全部客户端" onChange={setClientId} disabled={busy}
          style={{ minWidth: 170 }} options={clients.filter(client => client.models.includes('*') || client.models.includes(alias))
            .map(client => ({ value: client.id, label: client.id }))} />
        <Button type="primary" disabled={!alias || busy} onClick={() => void change('POST')}>捕获下一条</Button>
        <Button disabled={!evidence||!status.exportable||busy} onClick={async()=>{
          try{
            const data=await api('request-capture/export?id='+evidence!.gatewayRequestId);
            download('protocol-'+Date.now()+'.json',data);
          }catch(e){setError((e as Error).message);}
        }}>导出脱敏协议结构</Button>
        {evidence?.result&&!status.exportable&&<span>无可导出响应、格式不支持或超过采集上限</span>}
        <Button disabled={status.state === 'idle' || busy} onClick={() => void change('DELETE')}>清除全部预览</Button>
      </Space>
      {error && <Alert type="warning" message={error} showIcon />}
      {status.state === 'armed' && <Alert type="info" showIcon message={`等待 ${status.alias}${status.clientId ? ' · ' + status.clientId : ''} 的请求`} />}
      <Table size="small" rowKey="id" dataSource={status.rows??[]} scroll={{x:900}}
        locale={{emptyText:'暂无临时预览，请选择模型后点击「捕获下一条」'}}
        pagination={{current:page,pageSize:size,showSizeChanger:true,pageSizeOptions:[5,10,20,50],
          showQuickJumper:true,showTotal:(n,[a,b])=>a+'–'+b+' / 共 '+n+' 条',
          onChange:(p,s)=>{
            const next=s===size?p:1;
            setPage(next);setSize(s);setSelected(status.rows?.[(next-1)*s]?.id);
          }}}
        columns={[
          {title:'捕获时间',render:(_,r)=>new Date(r.capturedAt).toLocaleString()},
          {title:'模型',dataIndex:'alias'},{title:'客户端',dataIndex:'clientId'},
          {title:'请求 ID',render:(_,r)=><Typography.Text copyable={{text:r.id}}>{r.id.slice(0,8)}</Typography.Text>},
          {title:'状态',render:(_,r)=>r.result?.status??'处理中'},
          {title:'耗时 ms',render:(_,r)=>r.result?.elapsedMs??'—'},
          {title:'过期时间',render:(_,r)=>new Date(r.expiresAt).toLocaleTimeString()},
          {title:'操作',render:(_,r)=><Button size="small" type={evidence?.gatewayRequestId===r.id?'primary':'default'}
            onClick={()=>setSelected(r.id)}>查看预览</Button>}
        ]}/>
      {evidence && <>
        <Descriptions size="small" items={[
          { key: 'gateway', label: 'Gateway 请求 ID', children: evidence.gatewayRequestId },
          { key: 'runtime', label: 'Runtime 请求 ID', children: evidence.requestId ?? '未提供' },
          { key: 'task', label: '任务 ID', children: evidence.taskId ?? '未提供' },
          { key: 'session', label: '会话 ID', children: evidence.sessionId ?? '未提供' },
          { key: 'attempt', label: '执行尝试 ID', children: evidence.attemptId ?? '未提供' },
          { key: 'result', label: '结果', children: evidence.result ? [evidence.result.status, evidence.result.error].filter(Boolean).join(' · ') : '处理中' },
        ]} />
        <Tabs items={[
          { key: 'inbound', label: '收到的客户端请求', children: <Code value={json(evidence.inbound.body)} /> },
          { key: 'forwarded', label: '转发给模型', children: evidence.forwarded
            ? <><Typography.Text type="secondary">{evidence.forwarded.origin + evidence.forwarded.path}</Typography.Text>
              <Code value={json(evidence.forwarded.body)} /></> : <Typography.Text type="secondary">等待转发或已在网关校验阶段结束。</Typography.Text> },
          ...(evidence.forwarded ? [{ key: 'diff', label: '参数差异',
            children: <Diff before={evidence.inbound.body} after={evidence.forwarded.body} /> }] : []),
        ]} />
        {(evidence.inbound.truncated || evidence.forwarded?.truncated) && <Typography.Text type="secondary">请求结构过长，部分字段已截断。</Typography.Text>}
      </>}
    </Space>;
  return <Card styles={{body:{paddingTop:6}}}>
    <ConfigProvider locale={'default' in zhCN?zhCN.default:zhCN}><Tabs activeKey={tab} onChange={setTab} items={[
      {key:'history',label:'捕获请求',children:<CaptureHistory config={config} apply={apply}/>},
      {key:'preview',label:'临时请求预览',children:preview}
    ]}/></ConfigProvider>
  </Card>;
}

function Metrics({ rows, emptyText = '暂无请求日志' }: { rows?: Record<string, unknown>[]; emptyText?: string }) {
  return <Table dataSource={rows ?? []} rowKey={row => String(row.id)} size="small" locale={{ emptyText }} scroll={{ x: 860 }} columns={[
    { title: '时间', dataIndex: 'time', render: value => new Date(value).toLocaleString() },
    { title: '客户端', dataIndex: 'client' }, { title: '模式', dataIndex: 'mode' }, { title: '协议处理', dataIndex: 'processingMode' },
    { title: '模型', dataIndex: 'model' },
    { title: 'HTTP', dataIndex: 'status' }, { title: '耗时 ms', dataIndex: 'elapsedMs' },
    { title: '首 Token ms', dataIndex: 'firstTokenMs' }, { title: '错误', dataIndex: 'error' }, { title: '配置', dataIndex: 'revision' },
  ]} expandable={{ expandedRowRender: row => <Code value={json(row)} /> }} />;
}
function baseUrl() { return window.location.protocol + '//' + window.location.hostname + ':18080/v1'; }
function Integration({ config, tls, trustFile, refresh }: { config: Config; tls?: TlsStatus; trustFile?: string; refresh:()=>Promise<void> }) {
  const [changing,setChanging]=useState(false);
  const [httpError,setHttpError]=useState('');
  const [pendingHttp,toggleHttp]=useState<boolean>();
  const confirmHttp=async()=>{
      if (pendingHttp===undefined || changing) return;
      const enabled=pendingHttp;
      setChanging(true);setHttpError('');
      try {
        await api('tls/http','PATCH',{enabled,confirmPlaintext:enabled});
        await refresh();
      } catch(e) { setHttpError((e as Error).message+'。请刷新核对实际状态。'); }
      finally { setChanging(false);toggleHttp(undefined); }
  };
  const services = new Set(config.services.filter(service => service.enabled).map(service => service.id));
  const models = config.models.filter(model => model.enabled && services.has(model.service));
  const [chosenModel, setChosenModel] = useState(models[0]?.alias ?? '');
  const [chosenClient, setChosenClient] = useState('');
  const [protocol, setProtocol] = useState<'http' | 'https'>(tls?.apiBaseUrl ? 'https' : 'http');
  const [draftUrls, setDraftUrls] = useState<Partial<Record<'http' | 'https', string>>>({});
  const [key, setKey] = useState<string>();
  const [loading, setLoading] = useState(false);
  const [keyError, setKeyError] = useState('');
  const [shell, setShell] = useState<'bash' | 'powershell'>('bash');
  const [streaming, setStreaming] = useState(false);
  const [testMode, setTestMode] = useState<'models' | 'chat' | 'sse' | 'tool'>('models');
  const [running, setRunning] = useState(false);
  const [testError, setTestError] = useState('');
  const [report, setReport] = useState<{ revision: number; checks: {
    name: string; passed: boolean; request: object; response?: { status?: number; elapsedMs?: number };
  }[] }>();
  const generation = useRef(0);
  const alias = models.some(model => model.alias === chosenModel) ? chosenModel : models[0]?.alias ?? '';
  const clients = alias ? tls?.clients.filter(client => client.models.includes('*') || client.models.includes(alias)) ?? [] : [];
  const clientId = clients.find(client => client.id === chosenClient)?.id ?? clients[0]?.id;
  const httpHost = tls?.httpBind && tls.httpBind!=='0.0.0.0' && !tls.httpBind.includes(':') ? tls.httpBind :
    tls?.apiBaseUrl ? new URL(tls.apiBaseUrl).hostname : window.location.hostname;
  const httpUrl = tls?.httpPublicPort ? 'http://' + httpHost + (tls.httpPublicPort === 80 ? '' : ':' + tls.httpPublicPort) + '/v1' : '';
  const publishedUrl = protocol === 'https' ? tls?.apiBaseUrl ?? '' : httpUrl;
  const draftUrl = draftUrls[protocol] ?? publishedUrl;
  const url = integrationBase(draftUrl, protocol);
  const model = models.find(item => item.alias === alias);
  const currentTrustFile = protocol === 'https' ? trustFile : undefined;
  const canReveal = window.location.protocol === 'https:';
  const hideKey = () => {
    generation.current++;
    setKey(undefined);
    setKeyError('');
    setLoading(false);
  };
  const showKey = async () => {
    if (!clientId || !canReveal) return;
    const request = ++generation.current;
    setLoading(true);
    setKeyError('');
    try {
      const result = await api<{ apiKey: string }>('integration/key', 'POST', { clientId, alias });
      if (generation.current === request) setKey(result.apiKey);
    } catch (error) {
      if (generation.current === request) setKeyError((error as Error).message);
    } finally {
      if (generation.current === request) setLoading(false);
    }
  };
  useEffect(() => { setReport(undefined); setTestError(''); }, [protocol, alias, clientId, url, testMode]);
  const runTest = async () => {
    setRunning(true); setReport(undefined); setTestError('');
    try { setReport(await api('integration/test', 'POST', { protocol, clientId, alias, mode: testMode })); }
    catch (error) { setTestError((error as Error).message); }
    finally { setRunning(false); }
  };
  const copyExample = (value: string) => <div className="integration-example">
    <Typography.Text copyable={{ text: value, tooltips: ['复制示例', '已复制'] }}>复制示例</Typography.Text>
    <Code value={value} />
  </div>;
  return <Card><Form layout="vertical">
    <ConsumerTrust status={tls}/>
    {tls?.enabled && <div style={{margin:'16px 0'}}>
      <Modal open={pendingHttp!==undefined} title={pendingHttp?'允许通过 HTTP 访问模型 API？':'关闭 HTTP 接入？'}
        onCancel={()=>{if (!changing) toggleHttp(undefined);}} onOk={confirmHttp} confirmLoading={changing}
        cancelText="取消" okText={pendingHttp?'确认开启':'确认关闭'}>
        {pendingHttp?'HTTP 将明文传输 API Key、请求和响应。请仅在可信内网使用。HTTPS 和现有模型地址保持不变。':
          '关闭后，使用 HTTP 的客户端将无法发起新请求。请先将这些客户端切换到 HTTPS。'}
      </Modal>
      <Space wrap>
        <Typography.Text strong>允许 HTTP 接入</Typography.Text>
        <Switch aria-label="允许 HTTP 接入" checked={!!httpUrl} onChange={toggleHttp} loading={changing}
          disabled={!tls.managedHttp || running} checkedChildren="开" unCheckedChildren="关"/>
        <Typography.Text type="secondary">{tls.managedHttp
          ? '端口 '+tls.httpPort+' · '+(httpUrl?'HTTP、HTTPS 均可使用，HTTP 明文传输':'当前仅开放 HTTPS')+
            (tls.httpBind==='127.0.0.1'?' · HTTP 仅限网关主机访问':'')
          :'HTTP 由部署配置控制，请先映射端口并设置 HTTP_MANAGED=true'}</Typography.Text>
      </Space>
      {httpError && <Alert type="error" message={httpError}/>}
    </div>}
    <Row gutter={[16, 0]}>
      <Col xs={24} lg={6}><Form.Item label="接入协议" extra="仅切换下方地址和示例，不修改已接入的客户端。">
        <Radio.Group aria-label="接入协议" disabled={running} value={protocol} onChange={event => { hideKey(); setProtocol(event.target.value); }}>
          <Radio.Button value="http" disabled={!httpUrl}>HTTP</Radio.Button>
          <Radio.Button value="https" disabled={!tls?.apiBaseUrl}>HTTPS</Radio.Button>
        </Radio.Group>
      </Form.Item></Col>
      <Col xs={24} lg={7}><Form.Item label="模型" extra={alias ? '对外模型 ID：' + alias : undefined}>
        <ModelSelect config={{ ...config, models }} disabled={running} value={alias} change={value => { hideKey(); setChosenModel(value); }} />
      </Form.Item></Col>
      <Col xs={24} lg={11}><Form.Item label="Base URL">
        <Input aria-label="客户端 Base URL" disabled={running} value={draftUrl} onBlur={() => {
          if (url && draftUrls[protocol] !== undefined) setDraftUrls({ ...draftUrls, [protocol]: url });
        }} status={draftUrl && !url ? 'error' : undefined} onChange={event => {
          hideKey(); setDraftUrls({ ...draftUrls, [protocol]: event.target.value });
        }} />
      </Form.Item></Col>
    </Row>
    <Space wrap>
      <Radio.Group aria-label="请求方式" value={streaming} onChange={event => setStreaming(event.target.value)}>
        <Radio.Button value={false}>普通请求</Radio.Button><Radio.Button value={true}>流式请求</Radio.Button>
      </Radio.Group>
      {currentTrustFile && <Button href="/admin/tls/ca">下载客户端信任证书</Button>}
    </Space>
  </Form><Tabs className="after" onChange={hideKey} items={[
    { key: 'config', label: 'OpenAI Compatible / Runtime OS',
      children: <Descriptions column={1} bordered items={[
        { key: 'p', label: 'Provider', children: 'OpenAI Compatible' },
        { key: 'b', label: 'Base URL', children: url && <Typography.Text className="integration-value" copyable={{ text: url }}>{url}</Typography.Text> },
        { key: 'm', label: '网关对外模型 ID', children: alias && <Typography.Text copyable={{ text: alias }}>{alias}</Typography.Text> },
        ...(model?.displayName ? [{ key: 'name', label: '模型显示名称', children: model.displayName }] : []),
        ...(model ? [{ key: 'upstream', label: '上游实际模型 ID', children: model.upstream }] : []),
        ...(clients.length > 1 ? [{ key: 'client', label: '客户端', children: <Select aria-label="网关客户端"
          disabled={running} value={clientId} options={clients.map(client => ({ value: client.id }))} onChange={value => { hideKey(); setChosenClient(value); }} /> }] : []),
        { key: 'k', label: 'GATEWAY_API_KEY', children: <Space wrap>
          <Typography.Text className="integration-value" code={Boolean(key)}
            copyable={key ? { text: key, tooltips: ['复制 Key', '已复制'] } : false}>{key ?? '••••••••••••••••'}</Typography.Text>
          {key ? <Button size="small" onClick={hideKey}>隐藏 Key</Button>
            : <Button size="small" loading={loading} disabled={!clientId || !canReveal} onClick={() => void showKey()}>查看 Key</Button>}
          {!canReveal && <Typography.Text type="secondary">请通过 HTTPS 管理台查看</Typography.Text>}
          {canReveal && !clientId && <Typography.Text type="secondary">所选模型暂无授权客户端</Typography.Text>}
          {keyError && <Typography.Text type="danger" role="alert">{keyError}</Typography.Text>}
        </Space> },
      ]} /> },
    { key: 'java', label: 'LangChain4j / JVM', children: copyExample('// dev.langchain4j:langchain4j-open-ai:1.20.0\n'
      + (currentTrustFile ? '// sh import-java-ca.sh ' + currentTrustFile + ' gateway-trust.p12\n// JVM: -Djavax.net.ssl.trustStore=gateway-trust.p12 -Djavax.net.ssl.trustStoreType=PKCS12\n' : '')
      + 'var model = ' + (streaming ? 'OpenAiStreamingChatModel' : 'OpenAiChatModel') + '.builder()\n  .baseUrl('
      + json(url) + ')\n  .modelName(' + json(alias) + ')\n  .apiKey(System.getenv("GATEWAY_API_KEY"))\n  .build();\n'
      + 'var request = ChatRequest.builder().messages(UserMessage.from("Hello")).build();\n'
      + (streaming ? 'var done = new java.util.concurrent.CompletableFuture<ChatResponse>();\n'
        + 'model.chat(request, new StreamingChatResponseHandler() {\n  public void onPartialResponse(String token) { System.out.print(token); }\n'
        + '  public void onCompleteResponse(ChatResponse response) { done.complete(response); }\n'
        + '  public void onError(Throwable error) { done.completeExceptionally(error); }\n});\ndone.join();'
        : 'System.out.println(model.chat(request).aiMessage().text());')) },
    { key: 'py', label: 'Python SDK', children: copyExample((currentTrustFile ? '# export SSL_CERT_FILE=/path/to/' + currentTrustFile + '\n' : '') + 'import os\nfrom openai import OpenAI\n\nclient = OpenAI(base_url=' + json(url) +
      ', api_key=os.environ["GATEWAY_API_KEY"])\nresponse = client.chat.completions.create(model=' + json(alias)
      + ', messages=[{"role":"user","content":"Hello"}], stream=' + (streaming ? 'True' : 'False') + ')\n'
      + (streaming ? 'for chunk in response:\n    if chunk.choices:\n        print(chunk.choices[0].delta.content or "", end="", flush=True)' : 'print(response.choices[0].message.content)')) },
    { key: 'node', label: 'Node.js SDK', children: copyExample((currentTrustFile ? '// 启动前设置 NODE_EXTRA_CA_CERTS=/path/to/' + currentTrustFile + '\n' : '') + 'import OpenAI from "openai";\n\nconst client = new OpenAI({ baseURL: ' + json(url) +
      ', apiKey: process.env.GATEWAY_API_KEY });\nconst response = await client.chat.completions.create(' + json(sample(alias, streaming)) + ');\n'
      + (streaming ? 'for await (const chunk of response) {\n  process.stdout.write(chunk.choices[0]?.delta.content ?? "");\n}' : 'console.log(response.choices[0]?.message.content);')) },
    { key: 'curl', label: 'curl', children: <Space direction="vertical" className="full">
      <Space wrap>
        <Radio.Group aria-label="命令行环境" value={shell} onChange={event => setShell(event.target.value)}>
          <Radio.Button value="bash">Linux Bash</Radio.Button><Radio.Button value="powershell">Windows PowerShell</Radio.Button>
        </Radio.Group>
      </Space>
      {url && alias && copyExample(integrationCurl(url, sample(alias, streaming), streaming, shell, currentTrustFile))}
    </Space> },
  ]} />
  <Card className="after" title="在线接口测试">
    <Space direction="vertical" className="full">
      <Typography.Text type="secondary">从网关所在服务器测试已发布的 {protocol.toUpperCase()} 监听。客户端网络可达性可用 curl 示例验证。</Typography.Text>
      <Space wrap>
        <Select aria-label="在线测试项目" value={testMode} disabled={running} onChange={setTestMode} options={[
          { value: 'models', label: '连接、认证和模型列表' }, { value: 'chat', label: '普通对话与映射' },
          { value: 'sse', label: '流式对话与映射' }, { value: 'tool', label: '工具调用协议与映射' },
        ]} />
        <Button type="primary" loading={running} disabled={!url || url !== publishedUrl || !clientId || !alias} onClick={() => void runTest()}>运行测试</Button>
      </Space>
      {url && url !== publishedUrl && <Typography.Text type="secondary">恢复已发布的 Base URL 后可运行在线测试。</Typography.Text>}
      {testError && <Alert type="error" message={testError} showIcon />}
      {report && <Table size="small" pagination={false} rowKey="name" dataSource={report.checks}
        expandable={{ expandedRowRender: entry => <Code value={json({ request: entry.request, response: entry.response, revision: report.revision })} /> }}
        columns={[
          { title: '检测项', dataIndex: 'name' },
          { title: '结果', render: (_, entry) => <Tag color={entry.passed ? 'green' : 'red'}>{entry.passed ? '通过' : '失败'}</Tag> },
          { title: 'HTTP', render: (_, entry) => entry.response?.status ?? '—' },
          { title: '耗时', render: (_, entry) => entry.response?.elapsedMs === undefined ? '—' : entry.response.elapsedMs + ' ms' },
        ]} />}
    </Space>
  </Card></Card>;
}
function History({ revision, attempt, restored }: { revision: Revision; attempt: (fn: () => Promise<void>) => Promise<void>; restored: () => Promise<void> }) {
  const [modal,dialogs]=Modal.useModal();
  const [rows, setRows] = useState<{ version: number; time: string; action: string }[]>([]);
  useEffect(() => { void attempt(async () => setRows(await api('history'))); }, [revision.version]);
  const restore = async (file: File) => {
    const backup = JSON.parse(await file.text());
    modal.confirm({ title: '发布导入的配置', onOk: () => attempt(async () => {
      await api('restore', 'POST', { version: revision.version, config: backup.config }); await restored();
    }) });
  };
  return <Card extra={<Space wrap><Button onClick={() => attempt(async () => download('gateway-config.json', await api('backup')))}>导出配置</Button>
    <label className="file"><span>导入配置</span><input type="file" aria-label="导入配置" accept=".json,application/json" onChange={event => {
      const file = event.target.files?.[0]; if (file) void attempt(() => restore(file)); event.target.value = '';
    }} /></label></Space>}>
    {dialogs}<Table rowKey="version" dataSource={rows} columns={[
      { title: '版本', dataIndex: 'version' }, { title: '时间', dataIndex: 'time' }, { title: '操作', dataIndex: 'action' },
      { title: '管理', render: (_, row) => <Space>
        <Button size="small" onClick={() => attempt(async () => {
          const before = await api<Revision>('history/' + row.version);
          modal.info({ title: '与当前配置的字段差异', width: 850, content: <Diff before={before.config} after={revision.config} /> });
        })}>差异</Button>
        <Button size="small" disabled={row.version === revision.version} onClick={() => modal.confirm({
          title: '将配置 v' + row.version + ' 作为新版本发布',
          onOk: () => attempt(async () => { await api('rollback', 'POST', { version: revision.version, target: row.version }); await restored(); }),
        })}>回滚</Button>
      </Space> },
    ]} />
  </Card>;
}
// Keep both styles available even when a separate stylesheet request fails.
const adminStyles = document.createElement('style');
adminStyles.textContent = resetCss + '\n' + layoutCss;
document.head.append(adminStyles);
createRoot(document.getElementById('root')!).render(<ConfigProvider button={{ autoInsertSpace: false }} theme={{
  algorithm: theme.defaultAlgorithm, token: { colorPrimary: '#087c71', colorText: '#17283b',
    colorBgLayout: '#f3f6fa', borderRadius: 8, fontFamily: 'system-ui, "Microsoft YaHei", sans-serif' },
}}><App /></ConfigProvider>);
