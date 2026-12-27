// Display only authoring inputs. Keep existing release, access and execution
// settings on the draft so editing a label cannot reset a stored policy.
const executionInputs = {
  commandTemplate: ['commandTemplate', 'parameterSchemaJson'],
  sqlTemplate: ['databaseType', 'datasourceId', 'sqlTemplate', 'parameterSchemaJson'],
  jmxTemplate: ['serviceUrl', 'username', 'password', 'queriesJson'],
};

const inputs = {
  ...executionInputs,
  ssh: ['hostname', 'port', 'username', 'authType', 'password', 'privateKey', 'passphrase', 'hostKeyFingerprint'],
  sql: ['databaseType', 'driverClass', 'jdbcUrl', 'username', 'password', 'metadataScopeValue'],
  http: ['technicalType', 'method', 'urlTemplate', 'headersJson', 'bodyTemplate', 'sessionConfigJson', 'inputSchemaJson'],
  api: ['gatewayId', 'method', 'urlTemplate', 'headers', 'bodyTemplate', 'inputSchema'],
  query: ['datasourceId', 'sqlTemplate', 'sqlSteps', 'queryParameters'],
};

export function skillFields(kind, fields) {
  const byKey = new Map(fields.map(field => [field.key, field]));
  const title = byKey.has('name') ? 'name' : 'title';
  const execution = Object.hasOwn(executionInputs, kind);
  const identifier = execution ? 'code' : 'toolName';
  const labels = { [title]: '中文简称', [identifier]: '英文名称', description: 'Skills 描述' };
  const supportsNotes = kind === 'api' || kind === 'query';
  if (supportsNotes) byKey.set('dataDescription', {
    key: 'dataDescription', label: '数据说明（选填）', type: 'textarea', rows: 3, span: 'col-12',
    section: 'basic', sectionTitle: '名称与用途', required: false,
    placeholder: '可说明一行数据代表什么、统计范围和使用限制。仅填写已确认的业务知识，请勿填写账号、密码或个人信息。',
    visible: form => form.sourceKind !== 'SQL_STUDIO',
  });
  return [...Object.keys(labels), ...(supportsNotes ? ['dataDescription'] : []), ...inputs[kind]].filter(key => byKey.has(key)).map(key => {
    const field = byKey.get(key);
    if (key === 'dataDescription') return field;
    if (labels[key]) return {
      ...field, skillKind: kind, label: labels[key], required: true, section: 'basic', sectionTitle: '名称与用途',
      sectionSubtitle: '', span: key === 'description' ? 'col-12' : 'col-md-6',
      help: key === identifier ? field.help : '',
      ...(key === 'description' ? { rows: 4,
        placeholder: '说明适用场景、所需参数、返回数据和使用边界。请勿填写密码或令牌。' } : {}),
    };
    const query = field.section === 'query';
    const result = { ...field, section: query ? 'query' : 'connection',
      sectionTitle: execution ? '执行配置' : query ? '查询与测试' : '数据源配置', sectionSubtitle: '' };
    if (kind === 'ssh' && ['password', 'privateKey', 'passphrase'].includes(key)) {
      result.visible = form => form.authType === (key === 'password' ? 'PASSWORD' : 'PRIVATE_KEY');
      if (key === 'passphrase') result.type = 'password';
    }
    return result;
  });
}

export function skillBatch(text, datasourceId) {
  const rows = JSON.parse(text);
  if (!Array.isArray(rows) || !rows.length) throw Error('请输入非空的模板数组');
  const names = new Set();
  return JSON.stringify(rows.map((row, i) => {
    const fail = message => { throw Error('第 ' + (i + 1) + ' 项' + message); };
    for (const key of ['title', 'toolName', 'description', 'query']) {
      if (typeof row?.[key] !== 'string' || !row[key].trim()) fail('缺少 ' + key);
    }
    const code = row.toolName.trim();
    if (!/^[a-zA-Z][a-zA-Z0-9_]{1,127}$/.test(code)) fail('英文名称格式无效');
    if (names.has(code.toLowerCase())) fail('英文名称重复');
    names.add(code.toLowerCase());
    const source = datasourceId || row.datasourceId;
    if (typeof source !== 'string' || !source.trim()) fail('缺少数据源');
    return {
      templateType: 'DATABASE_QUERY', templateName: row.title.trim(), templateCode: code,
      description: row.description.trim(),
      datasourceId: source.trim(),
      sqlSteps: [{ sqlCode: 'query', sqlName: row.title.trim(), sqlDescription: row.description.trim(),
        sqlContent: row.query.trim(), executionOrder: 1 }],
    };
  }));
}

// Compare normalized editor snapshots, not raw historical workflows against
// the editor's defaults. Omitted fields never become empty patches.
export function queryContent(payload, original) {
  const changes = {};
  for (const key of ['toolName', 'title', 'description', 'datasourceId', 'sqlTemplate', 'sqlSteps', 'inputSchema', 'dataDescription']) {
    if (payload[key] !== undefined && JSON.stringify(payload[key]) !== JSON.stringify(original?.[key])) {
      changes[key] = payload[key];
    }
  }
  if (original && !Object.keys(changes).length) return null;
  return changes;
}
