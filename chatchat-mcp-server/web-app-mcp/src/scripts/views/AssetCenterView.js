import TemplateGrants from '../../components/TemplateGrants.vue';
import { businessPolicy } from '../../utils/business-policy';
import MetadataImport from '../../components/MetadataImport.vue';
import { getUser } from '../../services/session';
import { skillFields } from '../../utils/skill-contract';
import CrudCatalog from '../../components/CrudCatalog.vue';
import ModalPanel from '../../components/ModalPanel.vue';
import { assetsApi as api, newsApi } from '../../services/api';
import { prettyJson } from '../../utils/json';

const objectSchemaText = JSON.stringify({
  type: 'object',
  properties: {},
  required: [],
  additionalProperties: true
}, null, 2);

export default {
  name: 'AssetCenterView',
  components: { CrudCatalog, ModalPanel, MetadataImport, TemplateGrants },
  emits: ['notify', 'error', 'result'],
  data() {
    return {
      api,
      canImport: getUser().toLowerCase() === 'admin',
      activeTab: 'ssh',
      activeTemplateTab: 'ssh-template',
      visitedTabs: ['ssh'],
      templateVersions: {},
      busyAction: '',
      businessCategories: [],
      businessSystems: [],
      manageBusiness: false,
      enterpriseScenarioOptions: [],
      enterpriseMetadataStatusLoaded: false,
      searchBusy: false,
      searchResult: '',
      searchRows: [],
      assetIndexRebuildOpen: false,
      assetIndexRebuildType: '',
      templateImportOpen: false,
      templateImportResult: '',
      templateImport: {
        templateType: 'LINUX_CMD',
        dsl: ''
      },
      search: {
        indexType: 'datasource_metadata',
        query: '',
        tableName: '',
        database: '',
        assetName: '',
        assetType: '',
        env: '',
        databaseType: '',
        metadataType: '',
        scenario: '',
        status: '',
        labels: '',
        limit: 10,
        includeColumns: true
      },
      environmentOptions: envOptions(),
      databaseTypeOptions: databaseTypeOptions(),
      assetEnabledListFilters: [
        {
          key: 'enabled',
          label: '启用状态',
          placeholder: '全部状态',
          options: boolOptions()
        }
      ],
      searchIndexOptions: [
        { value: 'datasource_metadata', label: '元数据索引' },
        { value: 'sql_metadata', label: '关系库元数据（兼容入口）' },
        { value: 'ssh_host_assets', label: '服务器资产索引' },
        { value: 'sql_datasource_assets', label: '数据库资产索引' },
        { value: 'http_endpoint_assets', label: 'API 网关资产索引' },
        { value: 'http_endpoint_http_assets', label: '普通 HTTP 资产索引' },
        { value: 'http_endpoint_microservice_assets', label: '微服务资产索引' },
        { value: 'api_service_assets', label: 'API 服务资产索引' },
        { value: 'templates', label: '模板索引' },
        { value: 'database_query', label: '业务查询索引' },
        { value: 'api_services', label: 'API 服务模板索引' },
        { value: 'document_search', label: '文档索引' },
        { value: 'enterprise_metadata', label: '企业标准字段与词根索引（enterprise_metadata_catalog）' },
        { value: 'financial_data_asset', label: '金融数据索引（financial-data-asset）' },
        { value: 'news', label: '新闻资讯索引（OpenSearch）' }
      ],
      assetIndexRebuildOptions: [
        { value: '', label: '全部资产索引' },
        { value: 'ssh_host', label: '服务器资产索引' },
        { value: 'sql_datasource', label: '数据库资产索引' },
        { value: 'http_endpoint', label: 'API 网关资产索引' },
        { value: 'api_service', label: 'API 服务资产索引' }
      ],
      sqlExtraActions: [
        ...(getUser().toLowerCase() === 'admin' ? [{
          key: 'template-grants', label: '模板授权', type: 'primary', disabled: row => !row?.id,
          open: row => this.$refs.templateGrants.open(row.id)
        }] : []),
        {
          key: 'refresh-metadata',
          label: '刷新元数据',
          type: 'primary',
          disabled: row => !row?.id,
          successMessage: '元数据刷新完成',
          run: async row => {
            const result = await api.refreshSqlMetadata(row.id);
            this.$emit('result', { title: `${row.name} 元数据刷新结果`, value: result });
            if (result?.error) throw new Error(result.error);
            return result;
          }
        },
        {
          key: 'view-metadata', label: '查看元数据', disabled: row => !row?.id,
          run: async row => {
            const result = await api.getSqlMetadata(row.id);
            this.$emit('result', { title: `${row.name} 元数据快照`, value: result });
          }
        }
      ],
      sshDefaults: {
        enabled: false,
        categoryId: '',
        port: 22,
        environment: 'DEV',
        authType: 'PASSWORD',
        runtimeAction: 'confirm_required',
        connectTimeoutMs: 10000,
        commandTimeoutMs: 30000,
        allowedCommandsJson: '[]',
        routingLabelsJson: '[]',
        capabilitiesJson: '["ssh","linux_command_execute"]',
        governanceJson: ''
      },
      sqlDefaults: {
        enabled: false,
        categoryId: '',
        environment: 'DEV',
        databaseType: 'generic',
        metadataScopeType: 'JDBC_DATABASE',
        metadataAutoRefreshEnabled: false,
        metadataRefreshIntervalMinutes: 60,
        defaultTimeoutSeconds: 30,
        defaultMaxRows: 1000,
        runtimeAction: 'confirm_required',
        allowedTemplatesJson: '[]',
        allowedTablesJson: '[]',
        sensitiveTablesJson: '[]',
        sensitiveFieldsJson: '[]',
        routingLabelsJson: '[]',
        capabilitiesJson: '["jdbc","sql_query_execute","metadata"]',
        governanceJson: ''
      },
      httpDefaults: {
        method: 'GET',
        enabled: false,
        categoryId: '',
        environment: 'DEV',
        technicalType: 'HTTP',
        category: 'business_api',
        runtimeAction: 'readonly',
        timeoutMs: 10000,
        headersJson: '{}',
        inputSchemaJson: objectSchemaText,
        outputSchemaJson: objectSchemaText,
        capabilitySpecJson: '{}',
        dependencySpecJson: '{}',
        bodyTemplate: '',
        sessionConfigJson: '',
        routingLabelsJson: '["api_gateway","http_endpoint"]',
        capabilitiesJson: '["api_gateway","http","http_request"]',
        governanceJson: ''
      },
      commandTemplateDefaults: { enabled: false, parameterSchemaJson: objectSchemaText },
      sqlTemplateDefaults: { enabled: false, databaseType: 'generic', parameterSchemaJson: objectSchemaText },
      jmxTemplateDefaults: { enabled: false, serviceUrl: '', username: '', password: '', timeoutMs: 10000, queriesJson: '[]' },
      sshColumns: [
        { key: 'name', label: '资产名称' },
        { key: 'categoryId', label: '业务分类', formatter: value => this.categoryLabel(value) },
        { key: 'toolName', label: '工具名称', type: 'code' },
        { key: 'hostname', label: 'Host' },
        { key: 'environment', label: '环境' },
        { key: 'enabled', label: '状态', type: 'badge', formatter: value => value === false ? '停用' : '启用' }
      ],
      sqlColumns: [
        { key: 'name', label: '资产名称' },
        { key: 'categoryId', label: '业务分类', formatter: value => this.categoryLabel(value) },
        { key: 'toolName', label: '工具名称', type: 'code' },
        { key: 'databaseType', label: '数据库类型' },
        { key: 'environment', label: '环境' },
        { key: 'enabled', label: '状态', type: 'badge', formatter: value => value === false ? '停用' : '启用' }
      ],
      httpColumns: [
        { key: 'name', label: '资产名称' },
        { key: 'categoryId', label: '业务分类', formatter: value => this.categoryLabel(value) },
        { key: 'technicalType', label: '技术分类', formatter: technicalTypeLabel },
        { key: 'toolName', label: '工具名称', type: 'code' },
        { key: 'method', label: '方法' },
        { key: 'urlTemplate', label: 'URL' },
        { key: 'environment', label: '环境' },
        { key: 'enabled', label: '状态', type: 'badge', formatter: value => value === false ? '停用' : '启用' }
      ],
    };
  },
  computed: {
    businessCatalog() {
      const choices = items => items.map(([value,label]) => ({ value,label }));
      return executionCatalog('business','业务系统',[
        { key:'name', label:'系统名称', required:true },
        { key:'url', label:'系统访问地址', required:true, help:'请输入完整入口，优先使用 HTTPS。地址、目标 IP 或证书绑定变化时请新建资产。' },
        { key:'dynamicAccess', label:'授权动态接入', type:'checkbox', visible:f=>!f.id||f.dynamicAccess,
          help:'仅授权此内网站点。测试登录和保存均使用此地址，无需在服务器登记。旧资产沿用原通道。' },
        { key:'siteIp', label:'目标内网 IPv4', visible:f=>f.dynamicAccess, placeholder:'地址为 IP 时可留空，域名须指定实际内网 IP' },
        { key:'siteSpki', label:'证书公钥 SHA-256（可选）', visible:f=>f.dynamicAccess&&f.url?.startsWith('https://'),
          help:'默认验证受信任证书。自签证书需填写已核实的 SPKI Base64 摘要。' },
        { key:'allowHttp', type:'checkbox', label:'确认允许此入口明文传输', visible:f=>f.dynamicAccess&&f.url?.startsWith('http://'),
          help:'HTTP 会明文传输账号和数据。仅用于已获批准的内网入口。' },
        { key:'loginMode', label:'登录方式', type:'select', options:choices([['PASSWORD','账号密码'],['NONE','无需登录']]) },
        { key:'captchaType', label:'是否需要验证码及类型', type:'select', options:choices([['NONE','无需验证码'],['IMAGE','图片人工输入'],['SMS','短信人工输入']]) },
        { key:'username', label:'登录账号', type:'text', placeholder:'请输入登录账号' },
        { key:'password', label:'登录密码', type:'password', placeholder:'留空沿用原密码，修改账号或策略后请重新输入' },
        { key:'description', label:'系统描述', type:'textarea', span:'col-12' },
        { key:'operationMode', label:'操作策略', type:'select', required:true,
          options:choices([['READ_ONLY','只读'],['EDIT','允许编辑']]),
          help:'只读可查询和授权导出。允许编辑还需用户有写权限，并在本次任务中确认。' },
        { key:'editRoutes', label:'允许编辑的接口', type:'textarea', rows:3, span:'col-12',
          visible:form=>form.operationMode==='EDIT', placeholder:'PATCH /api/items/update',
          help:'每行填写方法和完整路径，仅支持同源 POST、PUT、PATCH。只登记专用保存接口，禁止通配符、查询参数及登录或只读接口。' },
        { key:'policy', label:'登录与只读访问策略 JSON', type:'textarea', rows:7, span:'col-12', required:true,
          ...businessPolicy },
        { key:'enabled', label:'启用', type:'checkbox' }
      ],{dynamicAccess:false,allowHttp:false,siteIp:'',siteSpki:'',enabled:false,operationMode:'READ_ONLY',editRoutes:'',loginMode:'PASSWORD',captchaType:'NONE',policy:''},
      api.listBusinessAssets,api.saveBusinessAssets,api.removeBusinessAssets,
      {loadItem: async item => ({operationMode:'READ_ONLY',editRoutes:'',...item, username: item.loginMode === 'PASSWORD' ? await api.businessAccount(item.id) : '', password:''}),
        formTestAction:api.testBusinessLogin, formPreviewType:'businessLogin', formTestLabel:'测试登录',
        columns:[{key:'name',label:'系统名称'},{key:'url',label:'访问地址'},{key:'loginMode',label:'登录方式'},
        {key:'captchaType',label:'验证码'},{key:'operationMode',label:'操作策略',formatter:v=>v==='EDIT'?'允许编辑':'只读'},{key:'enabled',label:'状态',formatter:v=>v?'启用':'停用'}]});
    },
    executionCatalogs() {
      return [
        ...(this.manageBusiness ? [executionCatalog('business-template','业务系统父模板',[
          { key:'name', label:'模板名称', required:true },
          { key:'tenantId', label:'所属租户 ID', required:true },
          { key:'assetId', label:'业务系统', type:'select', required:true, options:this.businessSystems.map(a=>({label:a.name,value:a.id})) },
          { key:'description', label:'用途', type:'textarea' },
          { key:'skills', label:'Skills 描述', type:'textarea', span:'col-12' },
          { key:'instructions', label:'操作说明与已验证经验', type:'textarea', span:'col-12',help:'不得填写账号、密码、会话或令牌。' },
          { key:'enabled', label:'启用', type:'checkbox' }
        ],{enabled:false},api.listBusinessTemplates,api.saveBusinessTemplates,api.removeBusinessTemplates,
        {columns:[{key:'name',label:'模板名称'},{key:'tenantId',label:'租户'},{key:'assetId',label:'业务系统',formatter:id=>this.businessSystems.find(a=>a.id===id)?.name||id},
          {key:'enabled',label:'状态',formatter:v=>v?'启用':'停用'}],searchableFields:['name','skills','description']})] : []),
        executionCatalog('ssh-template', 'SSH 命令模板', this.commandTemplateFields, this.commandTemplateDefaults,
          api.listCommandTemplates, api.saveCommandTemplate, api.deleteCommandTemplate),
        executionCatalog('sql-template', 'SQL 运维模板', this.sqlTemplateFields, this.sqlTemplateDefaults,
          api.listSqlTemplates, api.saveSqlTemplate, api.deleteSqlTemplate, {
            columns: executionColumns([{ key: 'databaseType', label: '数据库类型' }])
          }),
        executionCatalog('jmx-template', 'JMX 协议模板', this.jmxTemplateFields, this.jmxTemplateDefaults,
          api.listJmxTemplates, api.saveJmxTemplate, api.deleteJmxTemplate, {
            testAction: api.testJmxTemplate, formTestAction: api.testJmxTemplate, formTestLabel: '测试 JMX 连接'
          })
      ];
    },
    businessCategoryOptions() {
      return this.businessCategories
        .filter(category => category.enabled !== false)
        .map(category => ({ value: category.id, label: `${category.name} / ${category.code}` }));
    },
    httpCatalogs() {
      return [
        { tab: 'http', type: 'HTTP', title: 'HTTP / HTTPS 请求', subtitle: '维护 HTTP/HTTPS 接口、请求参数和认证配置。' },
        { tab: 'microservice', type: 'MICROSERVICE', title: '微服务网关', subtitle: '维护共享网关地址、公共请求头与动态认证。服务路径在 API 能力模板中配置。' }
      ].map(catalog => ({
        ...catalog,
        defaults: { ...this.httpDefaults, technicalType: catalog.type, sharedGateway: catalog.type === 'MICROSERVICE' },
        fields: this.httpFields.filter(field => field.key !== 'technicalType' &&
          (catalog.type !== 'MICROSERVICE' || field.key !== 'inputSchemaJson')).map(field =>
          catalog.type === 'MICROSERVICE' && field.key === 'urlTemplate'
            ? { ...field, label: '网关基础地址', placeholder: 'https://api.example.com', help: '服务的具体路径在 API 能力模板中维护。' }
            : field),
        columns: this.httpColumns.filter(column => column.key !== 'technicalType'),
        filters: this.httpListFilters.map(filter => filter.key === 'gatewayAddress' && catalog.type === 'HTTP'
          ? { ...filter, label: '服务地址', placeholder: '全部服务地址' }
          : filter),
        list: async () => (await api.listHttp() || []).filter(item => httpAssetType(item) === catalog.type && (catalog.type !== 'MICROSERVICE' || item.sharedGateway)),
        save: asset => api.saveHttp({ ...asset, technicalType: catalog.type, sharedGateway: catalog.type === 'MICROSERVICE' })
      }));
    },
    assetListFilters() {
      return [...this.assetEnabledListFilters, { key: 'environment', label: '环境', placeholder: '全部环境', options: this.environmentOptions }];
    },
    httpListFilters() {
      return [
        ...this.assetListFilters,
        {
          key: 'gatewayAddress',
          label: '网关地址',
          placeholder: '全部网关地址',
          valueGetter: item => gatewayAddress(item?.urlTemplate),
          options: items => gatewayAddressOptions(items)
        },
        {
          key: 'categoryId',
          label: '业务分类',
          placeholder: '全部业务分类',
          options: () => this.businessCategoryOptions
        }
      ];
    },
    sshFields() {
      return assetFields('ssh', [
        { key: 'name', label: '资产名称', required: true, placeholder: '如 生产订单服务器', help: '资产名称使用业务可读名称，可用中文；工具名称才使用系统规范编码。' },
        { key: 'toolName', label: '工具名称', placeholder: '如 ssh_hive01', help: '服务器资产工具名按 ssh_ 前缀命名，例如 ssh_hive01、ssh_order_prod；只使用小写字母、数字和下划线，保存后会用于工具发布。' },
        { key: 'description', label: '工具描述', type: 'textarea', span: 'col-12', placeholder: '说明这台主机可用于哪些运维场景', help: '描述越清晰，模型越容易在合适场景选择该资产。' },
        { key: 'hostname', label: 'Host', required: true, placeholder: '如 10.10.1.23 或 server.example.com', help: '填写 MCP server 所在网络可访问的 IP 或域名，不要带 ssh://。' },
        { key: 'port', label: '端口', type: 'number', min: 1, step: 1, placeholder: '22', help: 'SSH 端口，必须是 1-65535 的数字。' },
        { key: 'username', label: '用户名', required: true, placeholder: '如 deploy 或 readonly', help: '建议使用低权限运维账号，避免使用 root。' },
        { key: 'authType', label: '认证方式', type: 'select', required: true, options: authTypeOptions(), placeholder: '选择密码或私钥认证' },
        { key: 'password', label: '密码', type: 'password', required: form => String(form.authType || '').toUpperCase() === 'PASSWORD', placeholder: '密码认证时填写' },
        { key: 'privateKey', label: '私钥', type: 'textarea', required: form => String(form.authType || '').toUpperCase() === 'PRIVATE_KEY', rows: 5, span: 'col-12', placeholder: '-----BEGIN OPENSSH PRIVATE KEY-----', help: '私钥认证时填写完整 PEM/OpenSSH 私钥内容。' },
        { key: 'passphrase', label: '私钥口令', placeholder: '私钥有口令时填写' },
        { key: 'hostKeyFingerprint', label: 'Host Key 指纹', placeholder: '如 SHA256:xxxx', help: '可选；填写后会校验主机指纹，提升连接安全性。' },
      ]);
    },
    sqlFields() {
      return assetFields('sql', [
        { key: 'name', label: '资产名称', required: true, placeholder: '如 生产交易库', help: '资产名称使用业务可读名称，可用中文；工具名称才使用系统规范编码。' },
        { key: 'toolName', label: '工具名称', placeholder: '如 db_query_mysql_metadata_prod', help: '数据库资产工具名按 db_query_ 前缀命名，建议格式 db_query_<数据库类型>_<用途>_<环境>，例如 db_query_mysql_metadata_prod；只使用小写字母、数字和下划线。' },
        { key: 'description', label: '工具描述', type: 'textarea', span: 'col-12', placeholder: '说明该数据源包含哪些业务数据，以及允许查询的范围', help: '建议写清楚库用途、数据敏感性和适用查询场景。' },
        { key: 'jdbcUrl', label: '连接地址', required: true, span: 'col-12', placeholder: 'JDBC URL、bolt://host:7687 或 https://host:9200', help: '关系库填写 JDBC URL；Neo4j 填写 Bolt/neo4j 地址；OpenSearch、Elasticsearch 填写 HTTP(S) 基础地址。账号和密码在下方维护。' },
        {
          key: 'driverClass',
          label: '查询驱动 / Driver Class',
          type: 'select',
          allowCreate: true,
          options: driverClassOptions(),
          onChange: (form, value) => { const type = String(value).replace(/-(http|native)$/, ''); if (nativeQueryTypes.includes(type)) setQueryAssetType(form, type); },
          placeholder: '选择查询驱动或输入自定义 JDBC Driver Class',
          help: '图库和检索选择内置原生查询驱动；关系库保留 JDBC 驱动类和自定义驱动支持。'
        },
        { key: 'databaseType', label: 'Database Type', type: 'select', options: databaseTypeOptions(), placeholder: '选择数据库类型', help: '数据库类型决定查询语法及默认驱动。', onChange: (form, value) => {
          setQueryAssetType(form, value);
        } },
        { key: 'username', label: '只读账号', placeholder: '如 readonly_user', help: '建议配置只读账号，避免使用 DDL/DML 权限账号。' },
        { key: 'password', label: '密码', type: 'password', placeholder: '数据库账号密码' },
        { key: 'metadataScopeValue', label: '元数据范围', placeholder: '绑定外部元数据时填写数据库名或库.模式，多个用逗号分隔' },
      ]);
    },
    httpFields() {
      return assetFields('http', [
        { key: 'name', label: '资产名称', required: true, placeholder: '如 订单中心网关接口', help: '资产名称使用业务可读名称，可用中文；工具名称才使用系统规范编码。' },
        { key: 'toolName', label: '工具名称', placeholder: '如 http_query_monitor_status', help: 'API 网关资产工具名按 http_ 前缀命名，查询类接口建议使用 http_query_<业务能力>，例如 http_query_monitor_status；只使用小写字母、数字和下划线。' },
        { key: 'technicalType', label: '技术分类', type: 'select', required: true, options: httpTechnicalTypeOptions(), placeholder: '选择微服务或普通 HTTP', help: '用于区分微服务接口与普通 HTTP 请求，并会写入检索索引和模型可见的资产元数据。' },
        { key: 'description', label: '工具描述', type: 'textarea', span: 'col-12', placeholder: '说明该 API 可查询或执行的业务能力', help: '建议写清楚接口用途、输入参数含义和返回结果范围。' },
        { key: 'method', label: '方法', type: 'select', required: true, options: methodOptions(), placeholder: '选择 HTTP 方法' },
        { key: 'urlTemplate', label: 'URL 模板', required: true, span: 'col-12', placeholder: '如 https://api.example.com/orders/{orderId}', help: '填写完整 HTTP/HTTPS 地址；路径变量使用 {参数名}，参数名需和入参 Schema 保持一致。' },
        {
          key: 'headersJson',
          label: '请求头',
          type: 'jsonObjectString',
          span: 'col-md-6',
          objectPresets: commonHttpHeaderPresets,
          help: '按键值对维护请求头，可从常用请求头中选择后再修改；保存时自动生成 Headers JSON。'
        },
        { key: 'inputSchemaJson', label: '入参 Schema', type: 'jsonSchemaString', span: 'col-md-6', help: '参数名必须和 URL 模板、Body 模板里的占位符一致；保存时自动生成 JSON Schema。' },
        {
          key: 'bodyTemplate', label: 'Body 模板', type: 'textarea', rows: 5, span: 'col-12',
          placeholder: '{\n  "data": {}\n}',
          help: 'POST、PUT、PATCH 支持 JSON 模板，普通变量使用 {{参数名}}。动态会话由下方配置自动写入，无需在模板中填写。'
        },
        {
          key: 'sessionConfigJson', label: '动态会话', type: 'gateway-session', span: 'col-12'
        },
      ]);
    },
    commandTemplateFields() {
      return executionFields('commandTemplate', [
        { key: 'commandTemplate', label: '命令模板', type: 'textarea', required: true, rows: 7, span: 'col-12' },
        parameterSchemaField()
      ]);
    },
    sqlTemplateFields() {
      return executionFields('sqlTemplate', [
        { key: 'databaseType', label: '数据库类型', type: 'select', required: true, options: databaseTypeOptions() },
        { key: 'datasourceId', label: '绑定数据源 ID', placeholder: '留空沿用资产授权范围' },
        { key: 'sqlTemplate', label: 'SQL 模板', type: 'textarea', required: true, rows: 8, span: 'col-12' },
        parameterSchemaField()
      ]);
    },
    jmxTemplateFields() {
      return executionFields('jmxTemplate', [
        {
          key: 'serviceUrl',
          label: 'JMX 服务器地址',
          required: true,
          span: 'col-12',
          placeholder: 'service:jmx:rmi:///jndi/rmi://127.0.0.1:9999/jmxrmi',
        },
        { key: 'username', label: 'JMX 用户名', placeholder: '未启用认证时留空' },
        { key: 'password', label: 'JMX 密码', type: 'password', placeholder: '留空表示不修改已保存密码' },
        {
          key: 'queriesJson',
          label: 'MBean 查询清单',
          type: 'textarea',
          required: true,
          rows: 14,
          span: 'col-12',
          help: 'JSON 数组；每项包含 name、objectName、attributes。objectName 支持 JMX 通配符。只执行属性读取，不调用 MBean 操作。'
        },
      ]);
    }
  },
  mounted() {
    this.loadBusinessCategories();
    api.businessAccess().then(allowed => { this.manageBusiness = allowed === true; }).catch(() => { this.manageBusiness = false; });
  },
  watch: {
    activeTab(tab) {
      if (!this.visitedTabs.includes(tab)) this.visitedTabs.push(tab);
      if (tab === 'index-search') this.loadEnterpriseMetadataStatus();
      if (tab === 'templates' && this.manageBusiness) api.listBusinessAssets().then(rows => { this.businessSystems = rows; }).catch(e => this.$emit('error', e));
    },
  },
  methods: {
    async loadBusinessCategories() {
      try {
        this.businessCategories = await api.listCategories() || [];
      } catch (error) {
        this.$emit('error', error);
      }
    },
    categoryLabel(id) {
      if (!id) return '-';
      const category = this.businessCategories.find(item => item.id === id);
      return category ? category.name : id;
    },
    async loadEnterpriseMetadataStatus() {
      if (this.enterpriseMetadataStatusLoaded) return;
      try {
        const status = await api.enterpriseMetadataStatus();
        this.enterpriseScenarioOptions = Array.isArray(status?.scenarios) ? status.scenarios : [];
        this.enterpriseMetadataStatusLoaded = true;
      } catch (error) {
        this.enterpriseScenarioOptions = [];
      }
    },
    testHttp(item, args) {
      return api.testHttp(item, args);
    },
    testSql(item) {
      return api.testSql(item);
    },
    testSsh(item) {
      return api.testSsh(item);
    },
    async refreshOpsTools() {
      await this.runAction('ops', () => api.refreshOps(), '运维/API网关工具已刷新');
    },
    async refreshSqlTools() {
      await this.runAction('sql', () => api.refreshSqlTools(), '数据库工具已刷新');
    },
    openAssetIndexRebuild() {
      this.assetIndexRebuildType = '';
      this.assetIndexRebuildOpen = true;
    },
    async submitAssetIndexRebuild() {
      const assetType = this.assetIndexRebuildType;
      await this.runAction('asset-index', () => api.rebuildAssetIndex(assetType), `${assetIndexRebuildLabel(assetType)}已重建`);
      this.assetIndexRebuildOpen = false;
    },
    async rebuildAllAssetIndexes() {
      await this.runAction('asset-index', () => api.rebuildAssetIndex(''), '资产索引已重建');
    },
    async rebuildTemplateIndex() {
      await this.runAction('template-index', () => api.rebuildTemplateIndex(), '模板索引已重建');
    },
    async rebuildEnterpriseMetadataIndex() {
      await this.runAction(
        'enterprise-metadata-index',
        () => api.rebuildEnterpriseMetadataIndex(),
        '企业标准字段与词根索引已从 Excel 重新导入'
      );
    },
    async runAction(key, action, title) {
      this.busyAction = key;
      try {
        const result = await action();
        this.$emit('notify', { title, message: result?.message || '' });
      } catch (error) {
        this.$emit('error', error);
      } finally {
        this.busyAction = '';
      }
    },
    async runSearch() {
      this.searchBusy = true;
      try {
        const request = this.searchRequest();
        const result = request.indexType === 'news'
          ? await this.runNewsIndexSearch(request)
          : await api.searchIndex(request);
        this.searchRows = Array.isArray(result?.results) ? result.results : [];
        this.searchResult = prettyJson(result, {});
      } catch (error) {
        this.$emit('error', error);
      } finally {
        this.searchBusy = false;
      }
    },
    async runNewsIndexSearch(request) {
      const output = await newsApi.searchIndex({ query: request.query, size: request.limit });
      if (!output?.success) throw new Error(output?.errorMessage || '新闻索引检索失败');
      const data = output?.data || {};
      const items = Array.isArray(data.items) ? data.items : [];
      return {
        indexType: 'news',
        physicalIndex: 'runtime-news-YYYY.MM.DD',
        count: Number(data.count || items.length),
        reference_urls: data.reference_urls || [],
        results: items.map(item => ({
          ...item,
          kind: item.documentKind || 'news_article',
          name: item.title,
          description: item.summary || item.content,
          publishedAt: item.publishTime
        }))
      };
    },
    searchRequest() {
      const labels = String(this.search.labels || '')
        .split(/[,，\s]+/)
        .map(item => item.trim())
        .filter(Boolean);
      return {
        indexType: this.search.indexType,
        query: this.search.query,
        tableName: this.search.tableName,
        database: this.search.database,
        schema: this.search.database,
        assetName: this.search.assetName,
        assetType: this.search.assetType,
        env: this.search.env,
        databaseType: this.search.databaseType,
        dbType: this.search.databaseType,
        metadataType: this.search.metadataType,
        scenario: this.search.scenario,
        status: this.search.status,
        labels,
        limit: this.search.limit,
        includeColumns: this.search.includeColumns
      };
    },
    openTemplateImport() {
      this.templateImportOpen = true;
      this.templateImportResult = '';
    },
    async validateTemplateDsl() {
      this.busyAction = 'template-validate';
      try {
        const result = await api.validateTemplateDsl(this.templateImport);
        this.templateImportResult = prettyJson(result, {});
      } catch (error) {
        this.$emit('error', error);
      } finally {
        this.busyAction = '';
      }
    },
    async importTemplateDsl() {
      this.busyAction = 'template-import';
      try {
        const result = await api.importTemplateDsl(this.templateImport);
        this.templateImportResult = prettyJson(result, {});
        this.$emit('notify', { title: '模板导入完成' });
        const tab = { LINUX_CMD: 'ssh-template', SQL_OPS: 'sql-template' }[this.templateImport.templateType];
        if (tab) this.templateVersions[tab] = (this.templateVersions[tab] || 0) + 1;
      } catch (error) {
        this.$emit('error', error);
      } finally {
        this.busyAction = '';
      }
    }
  }
};

function boolOptions(trueLabel = '启用', falseLabel = '停用') {
  return [{ value: true, label: trueLabel }, { value: false, label: falseLabel }];
}

function assetFields(kind, fields) {
  const result = skillFields(kind, fields);
  const field = { section: 'basic', sectionTitle: '名称与用途', span: 'col-md-6', type: 'select', required: true };
  result.splice(2, 0,
    { ...field, key: 'environment', label: '环境', options: envOptions() },
    { ...field, key: 'enabled', label: '状态', options: boolOptions() });
  return result;
}

function envOptions() {
  return ['DEV', 'TEST', 'UAT', 'PROD'].map(value => ({ value, label: value }));
}

function methodOptions() {
  return ['GET', 'POST', 'PUT', 'PATCH', 'DELETE'].map(value => ({ value, label: value }));
}

function httpAssetType(asset) {
  return String(asset?.technicalType || '').trim().toUpperCase() === 'MICROSERVICE' ? 'MICROSERVICE' : 'HTTP';
}

function httpTechnicalTypeOptions() {
  return [
    { value: 'MICROSERVICE', label: '微服务' },
    { value: 'HTTP', label: '普通 HTTP' }
  ];
}

function technicalTypeLabel(value) {
  return value === 'MICROSERVICE' ? '微服务' : '普通 HTTP';
}

function gatewayAddress(value) {
  const url = String(value || '').trim();
  if (!url) return '';
  try {
    const parsed = new URL(url);
    return `${parsed.protocol}//${parsed.host}`;
  } catch (error) {
    const match = url.match(/^(https?:\/\/[^/]+)/i);
    return match ? match[1] : url;
  }
}

function gatewayAddressOptions(items) {
  return [...new Set((Array.isArray(items) ? items : [])
    .map(item => gatewayAddress(item?.urlTemplate))
    .filter(Boolean))]
    .sort((left, right) => left.localeCompare(right))
    .map(value => ({ value, label: value }));
}

function authTypeOptions() {
  return ['PASSWORD', 'PRIVATE_KEY'].map(value => ({ value, label: value }));
}

function httpRuntimeActionOptions() {
  return [
    { value: 'readonly', label: '只读' },
    { value: 'confirm_required', label: '执行前确认' },
    { value: 'auto_execute', label: '自动执行' }
  ];
}

function commonHttpHeaderPresets() {
  return [
    { id: 'accept_json', key: 'Accept', label: 'Accept - 接收 JSON', value: 'application/json' },
    { id: 'content_type_json', key: 'Content-Type', label: 'Content-Type - JSON', value: 'application/json' },
    { id: 'content_type_form', key: 'Content-Type', label: 'Content-Type - 表单', value: 'application/x-www-form-urlencoded' },
    { id: 'authorization_bearer', key: 'Authorization', label: 'Authorization - Bearer Token', value: 'Bearer ${token}' },
    { id: 'api_key', key: 'X-API-Key', label: 'X-API-Key - API Key', value: '${apiKey}' },
    { id: 'request_id', key: 'X-Request-Id', label: 'X-Request-Id - 请求 ID', value: '${requestId}' },
    { id: 'trace_id', key: 'X-Trace-Id', label: 'X-Trace-Id - 链路追踪 ID', value: '${traceId}' },
    { id: 'user_agent', key: 'User-Agent', label: 'User-Agent', value: 'ChatChat-MCP/1.0' },
    { id: 'cache_control_no_cache', key: 'Cache-Control', label: 'Cache-Control - 不缓存', value: 'no-cache' },
    { id: 'accept_language_zh', key: 'Accept-Language', label: 'Accept-Language - 中文', value: 'zh-CN,zh;q=0.9' },
    { id: 'tenant_id', key: 'X-Tenant-Id', label: 'X-Tenant-Id - 租户 ID', value: '${tenantId}' },
    { id: 'env', key: 'X-Env', label: 'X-Env - 环境标识', value: '${env}' }
  ];
}

function metadataScopeOptions(form = {}) {
  if (form.databaseType === 'trino') return [{ value: 'TRINO_NAMESPACE', label: '指定 Catalog / Schema' }];
  if (form.databaseType === 'neo4j') return [{ value: 'GRAPH_DATABASE', label: '指定 Neo4j Database' }];
  if (['opensearch', 'elasticsearch'].includes(form.databaseType)) return [{ value: 'SEARCH_INDEX', label: '指定索引 / 别名' }];
  return [
    { value: 'JDBC_DATABASE', label: 'JDBC 当前数据库' },
    { value: 'LOGIN_USER_SCHEMA', label: '登录用户/Schema' },
    { value: 'EXPLICIT_SCHEMA', label: '指定数据库/Schema' }
  ];
}

function metadataScopeHint(form = {}) {
  if (form.databaseType === 'trino') return '填写 Catalog 或 Catalog.Schema，如 hive.sales';
  if (form.databaseType === 'neo4j') return '填写 Database，如 neo4j；留空使用 neo4j';
  if (['opensearch', 'elasticsearch'].includes(form.databaseType)) return '填写索引名或别名，如 news；必须明确配置范围';
  return '填写数据库或 Schema；测试连接后可选择可用范围';
}

function extractSqlMetadataScopeOptions(result) {
  const diagnostics = result?.diagnostics || {};
  const values = diagnostics.metadataScopeOptions || diagnostics.availableDatabases || diagnostics.availableSchemas || [];
  if (!Array.isArray(values)) return [];
  return [...new Set(values
    .map(value => value == null ? '' : String(value).trim())
    .filter(Boolean))]
    .sort((left, right) => left.localeCompare(right));
}

function databaseTypeOptions() {
  return [
    'generic',
    'mysql',
    'postgresql',
    'oracle',
    'hive',
    'inceptor',
    'goldendb',
    'dm',
    'tdsql',
    'tidb',
    'kingbase',
    'oceanbase',
    'sqlserver',
    'mariadb',
    'clickhouse',
    'trino', 'neo4j', 'opensearch', 'elasticsearch'
  ].map(value => ({ value, label: ({ neo4j: 'Neo4j', opensearch: 'OpenSearch', elasticsearch: 'Elasticsearch' })[value] || value }));
}

const nativeQueryTypes = ['neo4j', 'opensearch', 'elasticsearch'];
function setQueryAssetType(form, type) {
  form.databaseType = type;
  const native = nativeQueryTypes.includes(type);
  if (native) form.driverClass = type + '-native';
  else if (nativeQueryTypes.some(item => [item + '-http', item + '-native'].includes(form.driverClass))) form.driverClass = '';
  form.metadataScopeType = type === 'trino' ? 'TRINO_NAMESPACE' : type === 'neo4j' ? 'GRAPH_DATABASE'
    : native ? 'SEARCH_INDEX' : 'JDBC_DATABASE';
  const managed = ['jdbc', 'sql_query_execute', 'metadata', 'database_query', 'cypher_query', 'search_query', 'http', 'native_client'];
  let labels;
  try { labels = JSON.parse(form.capabilitiesJson || '[]'); } catch { return; }
  if (!Array.isArray(labels)) return;
  const custom = labels.filter(label => !managed.includes(label));
  form.capabilitiesJson = JSON.stringify([...custom, ...(native
    ? ['database_query', type === 'neo4j' ? 'cypher_query' : 'search_query', 'native_client', 'metadata']
    : ['jdbc', 'sql_query_execute', 'metadata'])]);
}
function isNativeQueryAsset(asset) {
  return nativeQueryTypes.some(type => [type + '-http', type + '-native'].includes(asset?.driverClass))
    || nativeQueryTypes.includes(asset?.databaseType);
}

function driverClassOptions() {
  return [
    { value: 'neo4j-native', label: 'Neo4j - 官方 Java Driver（Bolt）' },
    { value: 'opensearch-native', label: 'OpenSearch - 官方 REST Client' },
    { value: 'elasticsearch-native', label: 'Elasticsearch - 官方 REST Client' },
    { value: 'io.trino.jdbc.TrinoDriver', label: 'Trino - io.trino.jdbc.TrinoDriver' },
    { value: 'com.mysql.cj.jdbc.Driver', label: 'MySQL / TiDB / TDSQL / GoldenDB - com.mysql.cj.jdbc.Driver' },
    { value: 'org.mariadb.jdbc.Driver', label: 'MariaDB - org.mariadb.jdbc.Driver' },
    { value: 'org.postgresql.Driver', label: 'PostgreSQL - org.postgresql.Driver' },
    { value: 'oracle.jdbc.OracleDriver', label: 'Oracle - oracle.jdbc.OracleDriver' },
    { value: 'com.microsoft.sqlserver.jdbc.SQLServerDriver', label: 'SQL Server - com.microsoft.sqlserver.jdbc.SQLServerDriver' },
    { value: 'org.apache.hive.jdbc.HiveDriver', label: 'Hive / HiveServer2 - org.apache.hive.jdbc.HiveDriver' },
    { value: 'com.transwarp.jdbc.InceptorDriver', label: 'Inceptor - com.transwarp.jdbc.InceptorDriver' },
    { value: 'dm.jdbc.driver.DmDriver', label: 'DM 达梦 - dm.jdbc.driver.DmDriver' },
    { value: 'com.kingbase8.Driver', label: 'Kingbase - com.kingbase8.Driver' },
    { value: 'com.oceanbase.jdbc.Driver', label: 'OceanBase - com.oceanbase.jdbc.Driver' },
    { value: 'com.clickhouse.jdbc.ClickHouseDriver', label: 'ClickHouse - com.clickhouse.jdbc.ClickHouseDriver' },
    { value: 'org.h2.Driver', label: 'H2 - org.h2.Driver' }
  ];
}

function httpCategoryOptions() {
  return [
    { value: 'graph_database', label: '图数据库（Neo4j）' },
    { value: 'search_engine', label: '检索引擎（OpenSearch）' },
    { value: 'api_gateway', label: 'API 网关' },
    { value: 'business_api', label: '业务接口' },
    { value: 'monitoring', label: '监控接口' },
    { value: 'third_party', label: '第三方接口' },
    { value: 'webhook', label: 'Webhook' },
    { value: 'ops', label: '运维接口' },
    { value: 'other', label: '其他' }
  ];
}

function executionCatalog(name, title, formFields, defaults, listAction, saveAction, removeAction, extra = {}) {
  return {
    name, title, formFields, defaults, listAction, saveAction, removeAction,
    columns: executionColumns(), toggleAction: templateToggle(listAction, saveAction), ...extra
  };
}

function executionColumns(extra = []) {
  return [
    { key: 'title', label: '中文简称' },
    { key: 'code', label: '英文名称', type: 'code' },
    { key: 'description', label: 'Skills 描述', formatter: value => previewText(value, 128) },
    ...extra,
    { key: 'enabled', label: '状态', type: 'badge', formatter: value => value === false ? '停用' : '启用' }
  ];
}

function executionFields(kind, fields) {
  return skillFields(kind, [
    { key: 'title' },
    { key: 'code', help: '使用字母、数字、下划线或短横线，保存后作为模板标识。', readonly: form => !!form.id },
    { key: 'description', type: 'textarea' },
    ...fields
  ]);
}

function parameterSchemaField() {
  return { key: 'parameterSchemaJson', label: '执行参数', type: 'jsonSchemaString', span: 'col-12',
    emptyText: '无参数可留空。', descriptionPlaceholder: '参数用途和取值说明' };
}

function templateToggle(list, save) {
  return async (id, enabled) => {
    const current = (await list()).find(item => item.id === id);
    if (!current || current.publicationGroupId) throw Error('模板不存在或由发布流程管理');
    return save({ ...current, enabled });
  };
}

function previewText(value, maxLength = 80) {
  const text = String(value || '')
    .replace(/\s+/g, ' ')
    .trim();
  if (!text) return '-';
  return text.length > maxLength ? `${text.slice(0, maxLength)}...` : text;
}

function assetIndexRebuildLabel(assetType) {
  const labels = {
    ssh_host: '服务器资产索引',
    sql_datasource: '数据库资产索引',
    http_endpoint: 'API 网关资产索引',
    api_service: 'API 服务资产索引'
  };
  return labels[assetType] || '全部资产索引';
}
